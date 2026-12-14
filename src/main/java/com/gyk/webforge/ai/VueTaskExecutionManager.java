package com.gyk.webforge.ai;

import com.gyk.webforge.ai.memory.VueTaskHistoryLoader;
import com.gyk.webforge.ai.tools.VueProjectFiles;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.constant.AppConstant;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.ThrowUtils;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueTaskExecutionContext;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ChatMessageSerializer;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** 管理一次生成调用的目录、私有记忆和生命周期，AIService 仍按应用缓存。 */
@Component
@Slf4j
public class VueTaskExecutionManager {

    private final VueGenerationTaskMapper taskMapper;
    private final VueTaskHistoryLoader historyLoader;
    private final ConcurrentMap<AttemptKey, Session> sessions = new ConcurrentHashMap<>();
    private final ScheduledThreadPoolExecutor deadlines;

    /** 创建一个可随 Spring 容器销毁的截止时间调度器，所有会话共用一个线程。 */
    public VueTaskExecutionManager(VueGenerationTaskMapper taskMapper, VueTaskHistoryLoader historyLoader) {
        this.taskMapper = taskMapper;
        this.historyLoader = historyLoader;
        deadlines = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread thread = new Thread(runnable, "vue-task-deadline");
            thread.setDaemon(true);
            return thread;
        });
        deadlines.setRemoveOnCancelPolicy(true);
    }

    /** 核验持久化领取凭证，装入版本对应的需求，并绑定本次实际使用的 AIService。 */
    public VueTaskExecutionContext bindMemoryAndWorkspace(VueGenerationTaskClaim claim, Path projectDirectory,
                                                         AiCodeGeneratorService aiService, Consumer<Throwable> onTimeout) {
        ThrowUtils.throwIf(claim == null || projectDirectory == null || aiService == null || onTimeout == null,
                ErrorCode.PARAMS_ERROR, "Vue 执行会话参数不完整");
        VueGenerationTask task = requireClaim(claim);
        ThrowUtils.throwIf(!Files.isDirectory(projectDirectory, LinkOption.NOFOLLOW_LINKS),
                ErrorCode.OPERATION_ERROR, "任务工作目录尚未准备好");
        VueTaskExecutionContext context = new VueTaskExecutionContext(task.getAppId(), task.getId(),
                task.getAttemptNo(), projectDirectory, task.getDeadlineAt());
        Session session = new Session(context, historyLoader.load(task), aiService, onTimeout);
        AttemptKey key = key(context);
        ThrowUtils.throwIf(sessions.putIfAbsent(key, session) != null,
                ErrorCode.OPERATION_ERROR, "本次任务尝试已在执行");
        try {
            synchronized (session) {
                session.requireOpen();
                long delay = Math.max(1, Duration.between(LocalDateTime.now(ZoneOffset.UTC),
                        context.deadlineAt()).toMillis() + 1);
                session.timeout = deadlines.schedule(() -> terminate(session, timeoutError()), delay, TimeUnit.MILLISECONDS);
            }
            return context;
        } catch (RuntimeException error) {
            terminate(session, null);
            throw error;
        }
    }

    /** 只返回仍注册且有效的私有记忆，拒绝用旧上下文重新创建 SDK 缓存。 */
    public ChatMemory memory(VueTaskExecutionContext context) {
        Session session = requireSession(context);
        synchronized (session) {
            session.requireOpen();
            return session;
        }
    }

    /** 在会话锁内执行完整工具操作，关闭后不会再开始新的文件访问。 */
    public String withProjectFiles(Object memoryId, FileOperation operation) throws IOException {
        if (memoryId instanceof Long appId && appId > 0) {
            return operation.execute(new VueProjectFiles(appId));
        }
        ThrowUtils.throwIf(!(memoryId instanceof VueTaskExecutionContext),
                ErrorCode.OPERATION_ERROR, "文件工具缺少有效任务上下文");
        Session session = requireSession((VueTaskExecutionContext) memoryId);
        synchronized (session) {
            session.requireOpen();
            return operation.execute(new VueProjectFiles(session.context.projectDirectory()));
        }
    }

    /** 接受未过期的模型完成信号并释放会话；超时的完成信号按失败处理。 */
    public boolean complete(VueTaskExecutionContext context) {
        Session session = sessions.get(key(context));
        if (session == null || !session.context.equals(context)) {
            return false;
        }
        boolean expired = !context.deadlineAt().isAfter(LocalDateTime.now(ZoneOffset.UTC));
        return terminate(session, expired ? timeoutError() : null) && !expired;
    }

    /** 模型报错或启动失败时主动关闭；多次调用不会影响其他会话。 */
    public void close(VueTaskExecutionContext context) {
        Session session = sessions.get(key(context));
        if (session != null && session.context.equals(context)) {
            terminate(session, null);
        }
    }

    /** 逐项比较数据库中的执行凭证，防止使用旧尝试、旧截止时间或被替换的输入。 */
    private VueGenerationTask requireClaim(VueGenerationTaskClaim claim) {
        VueGenerationTask task = taskMapper.selectOneById(claim.taskId());
        ThrowUtils.throwIf(task == null || task.getStatus() != VueGenerationTaskStatus.GENERATING
                        || !Objects.equals(task.getAppId(), claim.appId())
                        || !Objects.equals(task.getUserId(), claim.userId())
                        || !Objects.equals(task.getAttemptNo(), claim.attemptNo())
                        || !Objects.equals(task.getPrompt(), claim.prompt())
                        || task.getBaseKind() != claim.baseKind()
                        || !Objects.equals(task.getBaseTaskId(), claim.baseTaskId())
                        || !Objects.equals(task.getDeadlineAt(), claim.deadlineAt())
                        || task.getDeadlineAt() == null
                        || !task.getDeadlineAt().isAfter(LocalDateTime.now(ZoneOffset.UTC)),
                ErrorCode.OPERATION_ERROR, "生成任务已失效或领取凭证不匹配");
        return task;
    }

    /** 同一业务尝试重新打开时调用标识也不同，旧回调不能借用新会话。 */
    private Session requireSession(VueTaskExecutionContext context) {
        Session session = sessions.get(key(context));
        ThrowUtils.throwIf(session == null || !session.context.equals(context),
                ErrorCode.OPERATION_ERROR, "任务执行会话已关闭");
        return session;
    }

    /** 先失效注册表及记忆，再在锁外清理实际代理的 SDK 缓存和通知超时。 */
    private boolean terminate(Session session, Throwable error) {
        synchronized (session) {
            if (session.closed) {
                return false;
            }
            session.closed = true;
            sessions.remove(key(session.context), session);
            if (session.timeout != null) {
                session.timeout.cancel(false);
            }
            session.delegate.clear();
        }
        session.aiService.evictChatMemory(session.context);
        if (error != null) {
            try {
                session.onTimeout.accept(error);
            } catch (RuntimeException notificationError) {
                log.warn("通知 Vue 执行会话结束失败，taskId={}", session.context.taskId(), notificationError);
            }
        }
        return true;
    }

    /** 创建统一的本地执行超时异常，数据库终态仍由任务协调器或超时收尾推进。 */
    private static BusinessException timeoutError() {
        return new BusinessException(ErrorCode.OPERATION_ERROR, "Vue 生成任务执行超时");
    }

    /** 业务尝试用于限制同时执行数，完整上下文用于识别具体一次调用。 */
    private static AttemptKey key(VueTaskExecutionContext context) {
        return new AttemptKey(context.taskId(), context.attemptNo());
    }

    /** 容器停止时关闭全部本地会话，释放记忆并停止截止时间线程。 */
    @PreDestroy
    public void destroy() {
        deadlines.shutdownNow();
        for (Session session : sessions.values()) {
            terminate(session, new BusinessException(ErrorCode.OPERATION_ERROR, "Vue 执行器已停止"));
        }
    }

    /** 文件工具在管理器控制的生命周期内执行，可传播磁盘异常。 */
    @FunctionalInterface
    public interface FileOperation {
        /** 使用本次会话唯一的项目文件入口执行工具逻辑。 */
        String execute(VueProjectFiles projectFiles) throws IOException;
    }

    /** 任务与尝试号组成一次业务执行资格。 */
    private record AttemptKey(long taskId, long attemptNo) { }

    /** 私有工具历史与固定需求组合；完整上下文达到大小上限时明确结束本次生成。 */
    private static final class Session implements ChatMemory {
        private static final int MAX_CONTEXT_BYTES = 512 * 1024;

        private final VueTaskExecutionContext context;
        private final List<ChatMessage> history;
        private final int historyBytes;
        private final ChatMemory delegate;
        private final AiCodeGeneratorService aiService;
        private final Consumer<Throwable> onTimeout;
        private int currentBytes;
        private int systemMessageBytes;
        private ScheduledFuture<?> timeout;
        private boolean closed;

        /** 使用本地窗口保存本轮临时工具消息，数据库中的任务需求承担跨任务恢复。 */
        private Session(VueTaskExecutionContext context, List<ChatMessage> history,
                        AiCodeGeneratorService aiService, Consumer<Throwable> onTimeout) {
            this.context = context;
            this.history = List.copyOf(history);
            this.historyBytes = ChatMessageSerializer.messagesToJson(history).getBytes(StandardCharsets.UTF_8).length;
            this.aiService = aiService;
            this.onTimeout = onTimeout;
            // 保留 SDK 的系统消息更新语义。由 add 中的字节上限约束大小，避免按消息条数淘汰工具结果。
            delegate = MessageWindowChatMemory.builder().id(context).maxMessages(Integer.MAX_VALUE).build();
        }

        /** 校验本地关闭标记和 UTC 截止时间，不依赖回调所在的线程。 */
        private void requireOpen() {
            ThrowUtils.throwIf(closed || !context.deadlineAt().isAfter(LocalDateTime.now(ZoneOffset.UTC)),
                    ErrorCode.OPERATION_ERROR, "任务执行会话已关闭或超时");
            ThrowUtils.throwIf(Files.exists(context.projectDirectory().getParent()
                            .resolve(AppConstant.VUE_TASK_FROZEN_MARKER), LinkOption.NOFOLLOW_LINKS),
                    ErrorCode.OPERATION_ERROR, "任务源码已经固定，不能继续编辑");
        }

        /** 返回不可变调用身份，作为 SDK 记忆键。 */
        @Override
        public Object id() {
            return context;
        }

        /** 接受当前有效调用的用户、工具和 AI 消息。 */
        @Override
        public synchronized void add(ChatMessage message) {
            requireOpen();
            // 每条消息留一个分隔符。SDK 更新系统消息时会替换旧值，容量也按替换后计算。
            int messageBytes = ChatMessageSerializer.messageToJson(message).getBytes(StandardCharsets.UTF_8).length + 1;
            boolean system = message instanceof SystemMessage;
            long nextBytes = (long) currentBytes + messageBytes - (system ? systemMessageBytes : 0);
            ThrowUtils.throwIf(nextBytes > MAX_CONTEXT_BYTES - historyBytes, ErrorCode.OPERATION_ERROR,
                    "Vue 生成上下文超过 512 KiB，请缩小本轮生成范围");
            delegate.add(message);
            currentBytes = (int) nextBytes;
            if (system) {
                systemMessageBytes = messageBytes;
            }
        }

        /** 系统提示始终在最前，其后固定放历史需求，最后放本轮完整消息。 */
        @Override
        public synchronized List<ChatMessage> messages() {
            requireOpen();
            List<ChatMessage> current = delegate.messages();
            List<ChatMessage> combined = new ArrayList<>();
            current.stream().filter(SystemMessage.class::isInstance).forEach(combined::add);
            combined.addAll(history);
            current.stream().filter(message -> !(message instanceof SystemMessage)).forEach(combined::add);
            return List.copyOf(combined);
        }

        /** 只清理本轮消息，历史需求在会话存续期间保持固定。 */
        @Override
        public synchronized void clear() {
            requireOpen();
            delegate.clear();
            currentBytes = 0;
            systemMessageBytes = 0;
        }
    }
}
