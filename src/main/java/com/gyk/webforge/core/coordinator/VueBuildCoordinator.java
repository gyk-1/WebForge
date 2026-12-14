package com.gyk.webforge.core.coordinator;

import com.gyk.webforge.core.builder.VueProjectBuilder;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.ThrowUtils;
import com.gyk.webforge.model.dto.vuetask.VueBuildTaskClaim;
import com.gyk.webforge.service.VueBuildWorkspaceService;
import com.gyk.webforge.service.VueGenerationTaskService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.file.Path;
import java.util.Optional;

/** 构建主流程依次领取、复制、运行、发布和提交，源码始终保持固定。 */
@Service
@Slf4j
public class VueBuildCoordinator {

    private final VueGenerationTaskService taskService;
    private final VueBuildWorkspaceService workspaceService;
    private final VueProjectBuilder builder;
    private final int buildTimeoutSeconds;

    /** 注入已有任务服务和构建器，任务截止时间覆盖目录准备、npm 和产物发布。 */
    public VueBuildCoordinator(VueGenerationTaskService taskService, VueBuildWorkspaceService workspaceService,
                                    VueProjectBuilder builder,
                                    @Value("${web-forge.vue-task.build-timeout-seconds:480}") int buildTimeoutSeconds) {
        ThrowUtils.throwIf(buildTimeoutSeconds <= 0, ErrorCode.PARAMS_ERROR, "构建超时时间必须大于零");
        this.taskService = taskService;
        this.workspaceService = workspaceService;
        this.builder = builder;
        this.buildTimeoutSeconds = buildTimeoutSeconds;
    }

    /** 在后台线程执行一轮构建，命令与文件操作不持有数据库事务。 */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void execute(long taskId) {
        // 1. 原子领取，只有一个消费者能取得本次尝试的执行资格。
        Optional<VueBuildTaskClaim> claimed = taskService.claimBuild(taskId, buildTimeoutSeconds);
        if (claimed.isEmpty()) {
            return;
        }
        VueBuildTaskClaim claim = claimed.get();
        String distRef;
        try {
            // 2. 从固定源码复制干净副本，npm 只修改本次构建目录。
            Path project = workspaceService.prepareBuildWorkspace(claim);

            // 3. 使用数据库给出的截止时间运行现有同步构建器。
            VueProjectBuilder.BuildResult result = builder.buildProject(project.toString(), claim.deadlineAt());
            ThrowUtils.throwIf(!result.success(), ErrorCode.OPERATION_ERROR,
                    result.message() == null ? "Vue 构建失败" : result.message());

            // 4. 校验并保存完整 dist，此时仍未对外提供这个版本。
            distRef = workspaceService.publishDist(claim, project);
        } catch (DataAccessException | TransactionException databaseError) {
            throw databaseError;
        } catch (RuntimeException buildError) {
            String message = buildError.getMessage();
            if (message == null || message.isBlank()) {
                message = "Vue 构建执行失败";
            }
            // 编译错误通常在输出末尾，按数据库字符上限保留末尾，不能把真正的报错截掉。
            int characters = message.codePointCount(0, message.length());
            String summary = characters <= 1024 ? message
                    : "…" + message.substring(message.offsetByCodePoints(0, characters - 1023));
            taskService.failBuild(claim.taskId(), claim.attemptNo(), "BUILD_EXECUTION_FAILED", summary);
            log.warn("Vue 构建失败，taskId={}, attemptNo={}", claim.taskId(), claim.attemptNo(), buildError);
            return;
        }

        // 5. SQL 再检查状态、尝试号和截止时间，接受后预览入口才会读取 distRef。
        if (!taskService.completeBuild(claim.taskId(), claim.attemptNo(), distRef)) {
            log.info("Vue 构建结果已失效，不发布预览，taskId={}, attemptNo={}", claim.taskId(), claim.attemptNo());
        }
    }
}
