package com.gyk.webforge.service.support;

import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单 JVM 内的应用操作占位。占位跨生成、排队、构建回调传递，不占用线程锁。
 * 不设置自动过期：等待超时不能证明旧执行者已经停止写文件。
 */
@Component
public class AppOperationGuard {

    private record Operation(UUID token, Long taskId) { }

    private final ConcurrentHashMap<Long, Operation> operations = new ConcurrentHashMap<>();

    public UUID start(Long appId) {
        UUID token = UUID.randomUUID();
        if (operations.putIfAbsent(appId, new Operation(token, null)) != null) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "应用正在处理中，请等待结束后再操作");
        }
        return token;
    }

    public void attachTask(Long appId, UUID token, Long taskId) {
        Objects.requireNonNull(taskId, "taskId");
        operations.compute(appId, (id, current) -> {
            if (current == null || !current.token().equals(token) || current.taskId() != null) {
                throw new IllegalStateException("应用操作与构建任务不匹配");
            }
            return new Operation(token, taskId);
        });
    }

    public boolean ownsGeneration(Long appId, UUID token) {
        Operation current = operations.get(appId);
        return current != null && current.token().equals(token) && current.taskId() == null;
    }

    public boolean ownsTask(Long appId, Long taskId) {
        Operation current = operations.get(appId);
        return taskId != null && current != null && Objects.equals(current.taskId(), taskId);
    }

    public void finishGeneration(Long appId, UUID token) {
        operations.computeIfPresent(appId, (id, current) ->
                current.token().equals(token) && current.taskId() == null ? null : current);
    }

    public void finishTask(Long appId, Long taskId) {
        if (taskId == null) {
            return;
        }
        operations.computeIfPresent(appId, (id, current) ->
                Objects.equals(current.taskId(), taskId) ? null : current);
    }

    public boolean isBusy(Long appId) {
        return operations.containsKey(appId);
    }
}
