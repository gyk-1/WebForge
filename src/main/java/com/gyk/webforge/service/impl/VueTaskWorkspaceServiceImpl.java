package com.gyk.webforge.service.impl;

import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.constant.AppConstant;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.ThrowUtils;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskBaseKind;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.service.VueTaskWorkspaceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

@Service
@Slf4j
public class VueTaskWorkspaceServiceImpl implements VueTaskWorkspaceService {

    private static final String READY_MARKER = ".prepared";

    private final VueGenerationTaskMapper taskMapper;
    private final VueVersionFiles local;
    private final Path workspaceRoot;
    private final VueSharedArtifacts shared;

    public VueTaskWorkspaceServiceImpl(VueGenerationTaskMapper taskMapper, String workspaceRoot) {
        this(taskMapper, workspaceRoot, new VueSharedArtifacts(""));
    }

    /** 将可配置的源码存储根目录转换为绝对路径，文件操作在准备任务时执行。 */
    @Autowired
    public VueTaskWorkspaceServiceImpl(
            VueGenerationTaskMapper taskMapper,
            @Value("${web-forge.vue-task.workspace-root:${user.dir}/tmp/vue_tasks}") String workspaceRoot,
            VueSharedArtifacts shared) {
        this.taskMapper = taskMapper;
        this.local = new VueVersionFiles(Path.of(workspaceRoot));
        this.workspaceRoot = local.root;
        this.shared = shared;
    }

    /** 在临时目录准备全部文件，再原子发布；已经准备完成的目录直接复用。 */
    @Override
    public Path prepareWorkspace(VueGenerationTaskClaim claim) {
        // 1. 获取任务
        VueGenerationTask task = requireActiveTask(claim);
        Path attemptRoot = workspaceRoot.resolve(Long.toString(task.getAppId()))
                .resolve(Long.toString(task.getId())).resolve("generation-" + task.getAttemptNo());
        String identity = task.getAppId() + "/" + task.getId() + "/" + task.getAttemptNo()
                + "/" + task.getBaseKind() + "/" + task.getBaseTaskId();
        Path staging = null;
        try {
            // 2. 创建根目录
            Files.createDirectories(workspaceRoot);
            // 3. 确保工作目录安全
            local.directory(workspaceRoot);
            // 4. 创建任务目录
            local.createParents(attemptRoot.getParent());
            ThrowUtils.throwIf(Files.exists(attemptRoot.resolve(AppConstant.VUE_TASK_FROZEN_MARKER), LinkOption.NOFOLLOW_LINKS),
                    ErrorCode.OPERATION_ERROR, "任务源码已经固定，不能重新准备为可编辑目录");
            // 5. 检查目录是否已经准备完成
            if (Files.exists(attemptRoot, LinkOption.NOFOLLOW_LINKS)) {
                return preparedProject(attemptRoot, identity);
            }
            // 6. 创建临时目录
            staging = Files.createTempDirectory(attemptRoot.getParent(), ".prepare-");
            // 7. 创建项目目录
            Path project = Files.createDirectory(staging.resolve("project"));
            if (task.getBaseKind() == VueGenerationTaskBaseKind.TASK) {
                // 8. 复制源码
                restoreBaseSource(task, project);
            }
            // 9. 创建准备标记
            Files.writeString(staging.resolve(READY_MARKER), identity, StandardCharsets.UTF_8);
            // 10. 确保任务
            requireActiveTask(claim);
            try {
                // 11. 移动临时目录
                Files.move(staging, attemptRoot, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException exception) {
                if (!Files.exists(attemptRoot, LinkOption.NOFOLLOW_LINKS)) {
                    throw exception;
                }
                // 12. 另一调用已经发布同一目录时，核对标记后复用，保留已有文件修改。
                return preparedProject(attemptRoot, identity);
            }
            return preparedProject(attemptRoot, identity);
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "准备 Vue 工作目录失败：" + exception.getMessage());
        } finally {
            if (staging != null) {
                VueVersionFiles.discardStaging(staging);
            }
        }
    }

    /** 收集普通源码文件并排序，使用流式读取计算内容指纹，不将大文件整体加载进内存。 */
    @Override
    public String calculateSourceHash(Path projectDirectory) {
        try {
            return local.hash(projectDirectory.toAbsolutePath().normalize(), true);
        } catch (IOException error) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "计算 Vue 源码摘要失败：" + error.getMessage());
        }
    }

    /** 固定本次尝试的源码，并在启用共享存储时发布经过摘要校验的副本。 */
    @Override
    public String freezeSource(VueGenerationTaskClaim claim, String expectedHash) {
        ThrowUtils.throwIf(expectedHash == null || !expectedHash.matches("[a-f0-9]{64}"),
                ErrorCode.PARAMS_ERROR, "源码摘要无效");
        VueGenerationTask task = requireActiveTask(claim);
        Path attemptRoot = workspaceRoot.resolve(Long.toString(task.getAppId()))
                .resolve(Long.toString(task.getId())).resolve("generation-" + task.getAttemptNo());
        String identity = task.getAppId() + "/" + task.getId() + "/" + task.getAttemptNo()
                + "/" + task.getBaseKind() + "/" + task.getBaseTaskId();
        Path temporaryMarker = null;
        try {
            Path project = preparedProject(attemptRoot, identity);
            ThrowUtils.throwIf(!expectedHash.equals(calculateSourceHash(project)),
                    ErrorCode.OPERATION_ERROR, "固定前源码发生变化");
            Path marker = attemptRoot.resolve(AppConstant.VUE_TASK_FROZEN_MARKER);
            if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                ThrowUtils.throwIf(!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                                || !expectedHash.equals(Files.readString(marker, StandardCharsets.UTF_8)),
                        ErrorCode.OPERATION_ERROR, "源码固定标记不匹配");
            } else {
                temporaryMarker = Files.createTempFile(attemptRoot, ".freeze-", ".tmp");
                Files.writeString(temporaryMarker, expectedHash, StandardCharsets.UTF_8);
                requireActiveTask(claim);
                Files.move(temporaryMarker, marker, StandardCopyOption.ATOMIC_MOVE);
            }
            if (shared.enabled()) {
                return shared.publishSource(claim.appId(), claim.taskId(), claim.attemptNo(), local, project,
                        expectedHash, () -> requireActiveTask(claim));
            }
            return workspaceRoot.relativize(project).toString().replace('\\', '/');
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "固定 Vue 源码失败：" + exception.getMessage());
        } finally {
            if (temporaryMarker != null) {
                try {
                    Files.deleteIfExists(temporaryMarker);
                } catch (IOException exception) {
                    log.warn("清理 Vue 源码固定临时标记失败：{}", temporaryMarker, exception);
                }
            }
        }
    }

    /** 从任务表核对执行状态、尝试号和源码起点，拒绝失效或不匹配的领取凭证。 */
    private VueGenerationTask requireActiveTask(VueGenerationTaskClaim claim) {
        ThrowUtils.throwIf(claim == null || claim.taskId() <= 0 || claim.attemptNo() <= 0
                        || claim.appId() <= 0 || claim.userId() <= 0,
                ErrorCode.PARAMS_ERROR, "生成领取凭证无效");
        VueGenerationTask task = taskMapper.selectOneById(claim.taskId());
        ThrowUtils.throwIf(task == null || task.getStatus() != VueGenerationTaskStatus.GENERATING
                        || !Objects.equals(task.getAppId(), claim.appId())
                        || !Objects.equals(task.getUserId(), claim.userId())
                        || !Objects.equals(task.getAttemptNo(), claim.attemptNo())
                        || task.getBaseKind() == null || task.getBaseKind() != claim.baseKind()
                        || !Objects.equals(task.getBaseTaskId(), claim.baseTaskId())
                        || !Objects.equals(task.getDeadlineAt(), claim.deadlineAt()) || task.getDeadlineAt() == null
                        || !task.getDeadlineAt().isAfter(LocalDateTime.now(ZoneOffset.UTC)),
                ErrorCode.OPERATION_ERROR, "生成任务已失效或领取凭证不匹配");
        return task;
    }

    /** 共享基准按版本还原，历史基准沿用原工作区中的源码。 */
    private void restoreBaseSource(VueGenerationTask task, Path target) throws IOException {
        ThrowUtils.throwIf(task.getBaseTaskId() == null, ErrorCode.OPERATION_ERROR, "基准任务未指定");
        VueGenerationTask base = taskMapper.selectOneById(task.getBaseTaskId());
        ThrowUtils.throwIf(base == null || !Objects.equals(base.getAppId(), task.getAppId())
                        || (base.getStatus() != VueGenerationTaskStatus.READY
                        && base.getStatus() != VueGenerationTaskStatus.BUILD_FAILED)
                        || base.getSourceRef() == null || base.getSourceRef().isBlank(),
                ErrorCode.OPERATION_ERROR, "基准源码版本不可用");
        if (VueSharedArtifacts.isShared(base.getSourceRef())) {
            shared.restoreSource(base.getSourceRef(), task.getAppId(), base.getId(), local, target);
        } else {
            local.copy(workspaceRoot.resolve(base.getSourceRef()).normalize(), target, true);
        }
    }

    /** 核对发布标记及项目目录，避免复用不完整或属于其他凭证的目录。 */
    private Path preparedProject(Path attemptRoot, String identity) throws IOException {
        local.directory(attemptRoot);
        Path marker = attemptRoot.resolve(READY_MARKER);
        ThrowUtils.throwIf(!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS)
                        || !identity.equals(Files.readString(marker, StandardCharsets.UTF_8)),
                ErrorCode.OPERATION_ERROR, "工作目录尚未完整准备或凭证不匹配");
        Path project = attemptRoot.resolve("project");
        local.directory(project);
        return project;
    }

}
