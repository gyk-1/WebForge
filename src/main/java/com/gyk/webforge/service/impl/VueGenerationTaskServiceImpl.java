package com.gyk.webforge.service.impl;

import cn.hutool.crypto.digest.DigestUtil;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.ThrowUtils;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueBuildTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueExpiredTask;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskSubmitRequest;
import com.gyk.webforge.model.entity.App;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.CodeGenTypeEnum;
import com.gyk.webforge.model.enums.VueGenerationTaskBaseKind;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.model.vo.vuetask.VueTaskProgressVO;
import com.gyk.webforge.service.VueGenerationTaskService;
import com.mybatisflex.core.query.QueryWrapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Service
public class VueGenerationTaskServiceImpl implements VueGenerationTaskService {

    private static final Pattern REQUEST_ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final int MAX_PROMPT_BYTES = 65_535;
    private static final List<String> ACTIVE_STATUSES = Arrays.stream(VueGenerationTaskStatus.values())
            .filter(VueGenerationTaskStatus::isActive)
            .map(Enum::name)
            .toList();

    private final VueGenerationTaskMapper taskMapper;
    private final TransactionTemplate transaction;
    private final int maxOutstanding;
    private final int queueTimeoutSeconds;
    private final int maxBuildRecoveries;
    private final int buildQueueTimeoutSeconds;
    private final MeterRegistry meters;
    private final Timer quotaAcquire;
    private final boolean replayProbeEnabled;

    public VueGenerationTaskServiceImpl(VueGenerationTaskMapper taskMapper, PlatformTransactionManager transactionManager,
                                        int maxOutstanding, int queueTimeoutSeconds, MeterRegistry meters) {
        this(taskMapper, transactionManager, maxOutstanding, queueTimeoutSeconds, meters, false);
    }

    public VueGenerationTaskServiceImpl(VueGenerationTaskMapper taskMapper, PlatformTransactionManager transactionManager,
                                        int maxOutstanding, int queueTimeoutSeconds, MeterRegistry meters, boolean replayProbeEnabled) {
        this(taskMapper, transactionManager, maxOutstanding, queueTimeoutSeconds, meters, replayProbeEnabled, 1, 120);
    }

    /** 所有实例使用相同的待处理上限与自动恢复预算。 */
    @Autowired
    public VueGenerationTaskServiceImpl(
            VueGenerationTaskMapper taskMapper,
            PlatformTransactionManager transactionManager,
            @Value("${web-forge.vue-task.max-outstanding:128}") int maxOutstanding,
            @Value("${web-forge.vue-task.queue-timeout-seconds:120}") int queueTimeoutSeconds,
            MeterRegistry meters,
            @Value("${web-forge.vue-task.replay-probe-enabled:false}") boolean replayProbeEnabled,
            @Value("${web-forge.vue-task.max-build-recoveries:1}") int maxBuildRecoveries,
            @Value("${web-forge.vue-task.build-queue-timeout-seconds:120}") int buildQueueTimeoutSeconds) {
        if (maxOutstanding < 1 || queueTimeoutSeconds < 1) {
            throw new IllegalArgumentException("Vue task capacity and queue timeout must be positive");
        }
        if (maxBuildRecoveries < 0 || buildQueueTimeoutSeconds < 1) {
            throw new IllegalArgumentException("Invalid Vue build recovery limit or queue timeout");
        }
        this.maxBuildRecoveries = maxBuildRecoveries;
        this.buildQueueTimeoutSeconds = buildQueueTimeoutSeconds;
        this.taskMapper = taskMapper;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.maxOutstanding = maxOutstanding;
        this.queueTimeoutSeconds = queueTimeoutSeconds;
        this.meters = meters;
        this.replayProbeEnabled = replayProbeEnabled;
        this.quotaAcquire = meters.timer("webforge.vue.admission.quota.acquire");
    }

    /** 在获取准入锁前校验参数，锁持有到入队事务提交。 */
    @Override
    public long submit(VueGenerationTaskSubmitRequest request) {
        validateRequest(request);
        String requestHash = DigestUtil.sha256Hex(Objects.toString(request.baseTaskId(), "") + "\n" + request.prompt());
        return measureAdmission("submit", () -> {
            if (replayProbeEnabled) {
                // 未命中的读视图必须在后续配额事务开始前释放。
                Long replayId = transaction.execute(status -> taskMapper.findConfirmedReplay(
                        request.appId(), request.userId(), request.requestId(), requestHash,
                        CodeGenTypeEnum.VUE_PROJECT.getValue()));
                if (replayId != null) {
                    return replayId;
                }
            }
            return transaction.execute(status -> submitInTransaction(request, requestHash));
        });
    }

    /** 先原子更新任务状态，再在同一事务内读取执行所需的数据。 */
    @Override
    public Optional<VueGenerationTaskClaim> claimGeneration(long taskId, int timeoutSeconds) {
        ThrowUtils.throwIf(taskId <= 0 || timeoutSeconds <= 0,
                ErrorCode.PARAMS_ERROR, "任务 ID 或生成超时时间无效");

        return transaction.execute(status -> {
            if (taskMapper.claimGeneration(taskId, timeoutSeconds) == 0) {
                return Optional.empty();
            }
            VueGenerationTask task = taskMapper.selectOneById(taskId);
            ThrowUtils.throwIf(task == null, ErrorCode.SYSTEM_ERROR, "领取后无法读取任务");
            return Optional.of(new VueGenerationTaskClaim(
                    task.getId(), task.getAttemptNo(), task.getAppId(), task.getUserId(), task.getPrompt(),
                    task.getBaseKind(), task.getBaseTaskId(), task.getDeadlineAt()));
        });
    }

    /** 保存冻结源码的引用，并把生成截止时间换成构建排队截止时间。 */
    @Override
    public boolean completeGeneration(long taskId, long attemptNo, String sourceRef, int buildQueueTimeoutSeconds) {
        ThrowUtils.throwIf(isBlankOrTooLong(sourceRef, 1024) || buildQueueTimeoutSeconds <= 0,
                ErrorCode.PARAMS_ERROR, "源码引用或构建排队超时时间无效");
        return finishGeneration(taskId, attemptNo, VueGenerationTaskStatus.BUILD_QUEUED,
                sourceRef, buildQueueTimeoutSeconds, null, null);
    }

    /** 直接结束无源码变更的任务，释放应用占用。 */
    @Override
    public boolean completeGenerationWithoutChanges(long taskId, long attemptNo) {
        return finishGeneration(taskId, attemptNo, VueGenerationTaskStatus.NO_CHANGE, null, null, null, null);
    }

    /** 校验错误信息的长度，写入生成失败终态并释放应用占用。 */
    @Override
    public boolean failGeneration(long taskId, long attemptNo, String errorCode, String errorSummary) {
        ThrowUtils.throwIf(isBlankOrTooLong(errorCode, 64) || isBlankOrTooLong(errorSummary, 1024),
                ErrorCode.PARAMS_ERROR, "生成错误码或摘要无效");
        return finishGeneration(taskId, attemptNo, VueGenerationTaskStatus.GEN_FAILED,
                null, null, errorCode, errorSummary);
    }

    /** 原子领取构建并递增尝试号，在事务提交后返回冻结源码和执行凭证。 */
    @Override
    public Optional<VueBuildTaskClaim> claimBuild(long taskId, int timeoutSeconds) {
        ThrowUtils.throwIf(taskId <= 0 || timeoutSeconds <= 0,
                ErrorCode.PARAMS_ERROR, "任务 ID 或构建超时时间无效");

        return transaction.execute(status -> {
            if (taskMapper.claimBuild(taskId, timeoutSeconds) == 0) {
                return Optional.empty();
            }
            VueGenerationTask task = taskMapper.selectOneById(taskId);
            ThrowUtils.throwIf(task == null, ErrorCode.SYSTEM_ERROR, "领取后无法读取任务");
            return Optional.of(new VueBuildTaskClaim(
                    task.getId(), task.getAttemptNo(), task.getAppId(), task.getSourceRef(), task.getDeadlineAt()));
        });
    }

    /** 校验预览产物引用，只有当前有效构建尝试可以将任务推进到 READY。 */
    @Override
    public boolean completeBuild(long taskId, long attemptNo, String distRef) {
        ThrowUtils.throwIf(isBlankOrTooLong(distRef, 1024), ErrorCode.PARAMS_ERROR, "预览产物引用无效");
        return finishBuild(taskId, attemptNo, VueGenerationTaskStatus.READY, distRef, null, null);
    }

    /** 保存构建失败原因并释放应用占用，冻结源码仍属于本任务。 */
    @Override
    public boolean failBuild(long taskId, long attemptNo, String errorCode, String errorSummary) {
        ThrowUtils.throwIf(isBlankOrTooLong(errorCode, 64) || isBlankOrTooLong(errorSummary, 1024),
                ErrorCode.PARAMS_ERROR, "构建错误码或摘要无效");
        return finishBuild(taskId, attemptNo, VueGenerationTaskStatus.BUILD_FAILED, null, errorCode, errorSummary);
    }

    /** 与提交共用准入锁，在独立事务中重新取得应用名额并完成构建入队。 */
    @Override
    public boolean retryBuild(long taskId, long userId) {
        ThrowUtils.throwIf(taskId <= 0 || userId <= 0, ErrorCode.PARAMS_ERROR, "任务或用户 ID 无效");
        // 这里只定位应用，锁定应用和配额后会重新校验任务。
        VueGenerationTask task = taskMapper.selectOneById(taskId);
        ThrowUtils.throwIf(task == null, ErrorCode.NOT_FOUND_ERROR, "任务不存在");
        return measureAdmission("retry", () -> transaction.execute(
                status -> retryBuildInTransaction(taskId, userId, task.getAppId())));
    }

    /** 读取过期阶段的快照，按主键和版本条件分批重新排队或记录失败。 */
    @Override
    public int expireTasks(int batchSize) {
        ThrowUtils.throwIf(batchSize <= 0, ErrorCode.PARAMS_ERROR, "超时收尾批次大小必须大于零");
        List<VueExpiredTask> recover = new ArrayList<>();
        List<VueExpiredTask> finish = new ArrayList<>();
        for (VueExpiredTask task : taskMapper.selectExpiredTasks(batchSize)) {
            if (task.status() == VueGenerationTaskStatus.BUILDING && task.buildRecoveryCount() < maxBuildRecoveries
                    && VueSharedArtifacts.isSourceFor(task.sourceRef(), task.appId(), task.id())) {
                recover.add(task);
            } else {
                finish.add(task);
            }
        }
        // 两批任务互不相交。一次提交后进程退出，剩余候选仍可被下轮扫描处理。
        int recovered = 0;
        if (!recover.isEmpty()) {
            recovered = transaction.execute(tx -> taskMapper.requeueExpiredBuilds(recover, maxBuildRecoveries, buildQueueTimeoutSeconds));
            if (recovered > 0) meters.counter("webforge.vue.build.recoveries").increment(recovered);
        }
        return finish.isEmpty() ? recovered : recovered + transaction.execute(tx -> taskMapper.expireTasks(finish));
    }

    /** 在一次短事务中读取指定任务、应用归属和最近成功版本。 */
    @Override
    public VueTaskProgressVO getTask(long taskId, long userId) {
        ThrowUtils.throwIf(taskId <= 0 || userId <= 0, ErrorCode.PARAMS_ERROR, "任务或用户 ID 无效");
        return transaction.execute(status -> {
            VueGenerationTask task = taskMapper.selectOneById(taskId);
            ThrowUtils.throwIf(task == null, ErrorCode.NOT_FOUND_ERROR, "任务不存在");
            requireOwnedVueApp(task.getAppId(), userId);
            return toProgress(task);
        });
    }

    /** 校验应用归属后读取最新任务，尚无任务的应用返回空结果。 */
    @Override
    public Optional<VueTaskProgressVO> getLatestTask(long appId, long userId) {
        ThrowUtils.throwIf(appId <= 0 || userId <= 0, ErrorCode.PARAMS_ERROR, "应用或用户 ID 无效");
        return transaction.execute(status -> {
            requireOwnedVueApp(appId, userId);
            VueGenerationTask task = findLatestTask(appId);
            return task == null ? Optional.empty() : Optional.of(toProgress(task));
        });
    }

    /** 查询应用时沿用提交所需的归属和 Vue 类型校验，使用普通读取。 */
    private void requireOwnedVueApp(long appId, long userId) {
        App app = taskMapper.selectAppById(appId);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR, "应用不存在");
        ThrowUtils.throwIf(!Objects.equals(app.getUserId(), userId), ErrorCode.NO_AUTH_ERROR);
        ThrowUtils.throwIf(!CodeGenTypeEnum.VUE_PROJECT.getValue().equals(app.getCodeGenType()),
                ErrorCode.PARAMS_ERROR, "只有 Vue 应用可以查询生成任务");
    }

    /** 组装任务进度并附上成功版本 ID，文件引用由后续产物路由解析。 */
    private VueTaskProgressVO toProgress(VueGenerationTask task) {
        VueGenerationTask latestReady = findLatestReadyTask(task.getAppId());
        boolean showPrompt = task.getStatus() == VueGenerationTaskStatus.QUEUED
                || task.getStatus() == VueGenerationTaskStatus.GENERATING
                || task.getStatus() == VueGenerationTaskStatus.GEN_FAILED;
        return new VueTaskProgressVO(
                task.getId(), task.getAppId(), showPrompt ? task.getPrompt() : null,
                task.getStatus(), task.getAttemptNo(), task.getDeadlineAt(),
                task.getErrorCode(), task.getErrorSummary(), task.getCreatedAt(), task.getUpdatedAt(),
                latestReady == null ? null : latestReady.getId());
    }

    /** 按受理时间及 ID 查询应用最新任务，供页面恢复和构建重试使用。 */
    private VueGenerationTask findLatestTask(long appId) {
        return taskMapper.selectOneByQuery(QueryWrapper.create()
                .eq(VueGenerationTask::getAppId, appId)
                .orderBy(VueGenerationTask::getCreatedAt, false)
                .orderBy(VueGenerationTask::getId, false)
                .limit(1));
    }

    /** 查询应用最近成功的源码和预览版本，供进度展示和自动选择基准使用。 */
    private VueGenerationTask findLatestReadyTask(long appId) {
        return taskMapper.selectOneByQuery(QueryWrapper.create()
                .eq(VueGenerationTask::getAppId, appId)
                .eq(VueGenerationTask::getStatus, VueGenerationTaskStatus.READY.name())
                .orderBy(VueGenerationTask::getCreatedAt, false)
                .orderBy(VueGenerationTask::getId, false)
                .limit(1));
    }

    /** 锁定应用后核对最新任务、重试资格和容量，重复点击直接返回处理中。 */
    private boolean retryBuildInTransaction(long taskId, long userId, long appId) {
        lockForAdmission(appId, userId);

        VueGenerationTask latest = findLatestTask(appId);
        ThrowUtils.throwIf(latest == null || !Objects.equals(latest.getId(), taskId),
                ErrorCode.OPERATION_ERROR, "已有更新任务，请在最新任务上操作");
        ThrowUtils.throwIf(!Objects.equals(latest.getUserId(), userId), ErrorCode.NO_AUTH_ERROR);
        if (latest.getStatus() == VueGenerationTaskStatus.BUILD_QUEUED
                || latest.getStatus() == VueGenerationTaskStatus.BUILDING) {
            return false;
        }
        ThrowUtils.throwIf(latest.getStatus() != VueGenerationTaskStatus.BUILD_FAILED
                        || isBlankOrTooLong(latest.getSourceRef(), 1024),
                ErrorCode.OPERATION_ERROR, "当前任务没有可重试的构建失败源码");
        requireCapacity(appId);

        int updated = taskMapper.retryBuild(taskId, latest.getAttemptNo(), buildQueueTimeoutSeconds);
        ThrowUtils.throwIf(updated != 1, ErrorCode.OPERATION_ERROR, "任务状态已变化，请刷新后重试");
        return true;
    }

    /** 用条件更新核对构建状态、尝试号和截止时间，终态同时清空截止时间。 */
    private boolean finishBuild(long taskId, long attemptNo, VueGenerationTaskStatus nextStatus,
                                String distRef, String errorCode, String errorSummary) {
        ThrowUtils.throwIf(taskId <= 0 || attemptNo <= 0, ErrorCode.PARAMS_ERROR, "任务 ID 或尝试号无效");
        return taskMapper.finishBuild(taskId, attemptNo, nextStatus, distRef, errorCode, errorSummary) == 1;
    }

    /** 用同一条条件更新核对生成状态、尝试号和截止时间。 */
    private boolean finishGeneration(long taskId, long attemptNo, VueGenerationTaskStatus nextStatus,
                                     String sourceRef, Integer buildQueueTimeoutSeconds,
                                     String errorCode, String errorSummary) {
        ThrowUtils.throwIf(taskId <= 0 || attemptNo <= 0, ErrorCode.PARAMS_ERROR, "任务 ID 或尝试号无效");
        return taskMapper.finishGeneration(taskId, attemptNo, nextStatus, sourceRef,
                buildQueueTimeoutSeconds, errorCode, errorSummary) == 1;
    }

    /** 按字符数检查数据库文本字段的长度，包含 Unicode 补充字符。 */
    private static boolean isBlankOrTooLong(String value, int maxLength) {
        return value == null || value.isBlank() || value.codePointCount(0, value.length()) > maxLength;
    }

    /** 校验请求格式以及提示词的 UTF-8 字节数上限。 */
    private static void validateRequest(VueGenerationTaskSubmitRequest request) {
        ThrowUtils.throwIf(request.appId() <= 0 || request.userId() <= 0,
                ErrorCode.PARAMS_ERROR, "应用或用户 ID 无效");
        ThrowUtils.throwIf(request.requestId() == null || !REQUEST_ID.matcher(request.requestId()).matches(),
                ErrorCode.PARAMS_ERROR, "请求 ID 无效");
        ThrowUtils.throwIf(request.prompt() == null || request.prompt().isBlank()
                        || request.prompt().getBytes(StandardCharsets.UTF_8).length > MAX_PROMPT_BYTES,
                ErrorCode.PARAMS_ERROR, "提示词为空或过长");
        ThrowUtils.throwIf(request.baseTaskId() != null && request.baseTaskId() <= 0,
                ErrorCode.PARAMS_ERROR, "基准任务 ID 无效");
    }

    /** 锁定应用行后，按查重、检查名额、选择源码起点的顺序完成入队。 */
    private long submitInTransaction(VueGenerationTaskSubmitRequest request, String requestHash) {
        lockForAdmission(request.appId(), request.userId());

        //2、检查请求 ID 是否重复提交
        VueGenerationTask existing = taskMapper.selectOneByQuery(QueryWrapper.create()
                .eq(VueGenerationTask::getAppId, request.appId())
                .eq(VueGenerationTask::getRequestId, request.requestId()));
        if (existing != null) {
            ThrowUtils.throwIf(!Objects.equals(existing.getUserId(), request.userId())
                            || !requestHash.equals(existing.getRequestHash()),
                    ErrorCode.OPERATION_ERROR, "请求 ID 已用于其他提交");
            return existing.getId();
        }
        //3、检查应用任务名额

        requireCapacity(request.appId());
        //4、选择源码起点
        Long baseTaskId = resolveBaseTaskId(request);
        VueGenerationTaskBaseKind baseKind = baseTaskId == null
                ? VueGenerationTaskBaseKind.EMPTY : VueGenerationTaskBaseKind.TASK;
        //5、构建任务对象
        VueGenerationTask task = VueGenerationTask.builder()
                .appId(request.appId())
                .userId(request.userId())
                .requestId(request.requestId())
                .requestHash(requestHash)
                .prompt(request.prompt())
                .baseKind(baseKind)
                .baseTaskId(baseTaskId)
                .status(VueGenerationTaskStatus.QUEUED)
                .deadlineAt(taskMapper.selectQueueDeadline(queueTimeoutSeconds))
                .build();
        //6、插入任务
        int inserted = taskMapper.insertSelective(task);
        ThrowUtils.throwIf(inserted != 1 || task.getId() == null, ErrorCode.SYSTEM_ERROR, "任务入队失败");
        return task.getId();
    }

    /** 首次快照读必须在两次锁定读之后，否则可能读到上个准入事务提交前的容量。 */
    private void lockForAdmission(long appId, long userId) {
        App app = taskMapper.lockAppById(appId);
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR, "应用不存在");
        ThrowUtils.throwIf(!Objects.equals(app.getUserId(), userId), ErrorCode.NO_AUTH_ERROR);
        ThrowUtils.throwIf(!CodeGenTypeEnum.VUE_PROJECT.getValue().equals(app.getCodeGenType()),
                ErrorCode.PARAMS_ERROR, "只有 Vue 应用可以进入生成或构建队列");
        ThrowUtils.throwIf(quotaAcquire.record(taskMapper::lockAdmission) == null, ErrorCode.SYSTEM_ERROR, "缺少任务配额行");
    }

    private void requireCapacity(long appId) {
        QueryWrapper activeForApp = QueryWrapper.create()
                .eq(VueGenerationTask::getAppId, appId)
                .in(VueGenerationTask::getStatus, ACTIVE_STATUSES);
        ThrowUtils.throwIf(taskMapper.selectCountByQuery(activeForApp) > 0,
                ErrorCode.OPERATION_ERROR, "该应用已有任务在处理");
        QueryWrapper allActive = QueryWrapper.create().in(VueGenerationTask::getStatus, ACTIVE_STATUSES);
        ThrowUtils.throwIf(taskMapper.selectCountByQuery(allActive) >= maxOutstanding,
                ErrorCode.TOO_MANY_REQUEST, "待处理任务已满，请稍后再试");
    }

    private <T> T measureAdmission(String operation, Supplier<T> work) {
        Timer.Sample sample = Timer.start(meters);
        String outcome = "error";
        try {
            T result = work.get();
            outcome = "success";
            return result;
        } catch (BusinessException ex) {
            if (ex.getCode() != ErrorCode.SYSTEM_ERROR.getCode()) {
                outcome = ex.getCode() == ErrorCode.TOO_MANY_REQUEST.getCode() ? "capacity" : "rejected";
            }
            throw ex;
        } finally {
            sample.stop(meters.timer("webforge.vue.admission", "operation", operation, "outcome", outcome));
        }
    }

    /** 优先使用显式指定的冻结源码，否则查找该应用最近一次成功的版本。 */
    private Long resolveBaseTaskId(VueGenerationTaskSubmitRequest request) {
        if (request.baseTaskId() != null) {
            VueGenerationTask base = taskMapper.selectOneById(request.baseTaskId());
            ThrowUtils.throwIf(base == null || !Objects.equals(base.getAppId(), request.appId())
                            || base.getSourceRef() == null || base.getSourceRef().isBlank()
                            || (base.getStatus() != VueGenerationTaskStatus.READY
                            && base.getStatus() != VueGenerationTaskStatus.BUILD_FAILED),
                    ErrorCode.PARAMS_ERROR, "基准源码版本不可用");
            return base.getId();
        }
        VueGenerationTask latestReady = findLatestReadyTask(request.appId());
        return latestReady == null ? null : latestReady.getId();
    }
}
