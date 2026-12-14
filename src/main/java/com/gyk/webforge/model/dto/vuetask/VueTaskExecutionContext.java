package com.gyk.webforge.model.dto.vuetask;

import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.ThrowUtils;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 单次生成调用的不可变上下文，由后端在领取任务、准备工作目录后创建。
 * 作为 MemoryId 传给 AIService，再由 ToolMemoryId 注入工具，不交给模型填写。
 *
 * @param appId 应用 ID
 * @param taskId 任务 ID
 * @param attemptNo 本次执行的尝试号
 * @param projectDirectory 已准备好的项目目录
 * @param deadlineAt 本次执行的 UTC 截止时间
 * @param invocationId 本次调用的唯一标识，防止关闭后重新打开同一凭证时接收旧回调
 */
public record VueTaskExecutionContext(long appId, long taskId, long attemptNo,
                                      Path projectDirectory, LocalDateTime deadlineAt, UUID invocationId) {

    /** 为后端发起的每次调用生成独立标识，不改变业务任务和尝试号。 */
    public VueTaskExecutionContext(long appId, long taskId, long attemptNo,
                                   Path projectDirectory, LocalDateTime deadlineAt) {
        this(appId, taskId, attemptNo, projectDirectory, deadlineAt, UUID.randomUUID());
    }

    /** 校验必要字段并固定目录表示；任务状态和目录归属由后续执行管理器核验。 */
    public VueTaskExecutionContext {
        ThrowUtils.throwIf(appId <= 0 || taskId <= 0 || attemptNo <= 0
                        || projectDirectory == null || deadlineAt == null || invocationId == null,
                ErrorCode.PARAMS_ERROR, "Vue 任务执行上下文无效");
        projectDirectory = projectDirectory.toAbsolutePath().normalize();
    }
}
