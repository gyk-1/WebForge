package com.gyk.webforge.ai;

import com.gyk.webforge.ai.memory.CompressingChatMemory;
import com.gyk.webforge.model.dto.vuetask.VueTaskExecutionContext;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolMemoryId;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** 使用真实 SDK 代理和工具调度，只替换模型，验证正式接入前的上下文传递方案。 */
class VueTaskExecutionContextIntegrationTest {

    @TempDir
    Path temporaryRoot;

    // 以下注册表和写文件工具仅用于验证 SDK 能力，正式执行管理器在下一步接入。
    private final Map<VueTaskExecutionContext, ChatMemory> sessions = new ConcurrentHashMap<>();
    private final ControlledStreamingModel model = new ControlledStreamingModel();
    private final RecordingTool tool = new RecordingTool();
    private final ContextAiService service = AiServices.builder(ContextAiService.class)
            .streamingChatModel(model)
            .chatMemoryProvider(this::requireMemory)
            .tools(tool)
            .build();

    /** 释放模拟模型的异步线程，测试不访问真实模型、数据库或 Redis。 */
    @AfterEach
    void closeModel() throws InterruptedException {
        model.executor.shutdownNow();
        assertTrue(model.executor.awaitTermination(5, TimeUnit.SECONDS));
    }

    /** 同一代理连续执行两个任务，目录、记忆分开，模型无法覆盖后端注入的上下文。 */
    @Test
    void sameServiceSeparatesDirectoriesAndMemoryAcrossTasks() throws Exception {
        VueTaskExecutionContext first = register(13, 1);
        CompletableFuture<ChatResponse> firstResult = start(first, "first-task");
        PendingResponse firstResponse = model.next();
        assertEquals(Set.of("relativePath", "content"),
                firstResponse.request().toolSpecifications().getFirst().parameters().properties().keySet());
        // 即使模型额外填写 context，也只能获得当前调用真实注入的 first。
        replyWithWrite(firstResponse, "first-task");
        firstResult.get(5, TimeUnit.SECONDS);
        ChatMemory firstMemory = sessions.get(first);
        closeSession(first);

        VueTaskExecutionContext second = register(14, 1);
        CompletableFuture<ChatResponse> secondResult = start(second, "second-task");
        PendingResponse secondResponse = model.next();
        assertTrue(secondResponse.request().messages().toString().contains("shared-history"));
        assertFalse(secondResponse.request().messages().toString().contains("first-task"));
        replyWithWrite(secondResponse, "second-task");
        secondResult.get(5, TimeUnit.SECONDS);

        assertEquals("first-task", Files.readString(first.projectDirectory().resolve("App.vue")));
        assertEquals("second-task", Files.readString(second.projectDirectory().resolve("App.vue")));
        assertEquals(List.of(first, second), tool.received);
        assertNotSame(firstMemory, sessions.get(second));
        assertFalse(sessions.get(second).messages().toString().contains("first-task"));
        assertTrue(tool.threads.stream().allMatch(name -> name.startsWith("fake-vue-model")));
    }

    /** 同一任务的不同尝试也各有上下文，交错回调不会使用对方目录或记忆。 */
    @Test
    void interleavedAttemptsKeepTheirOriginalContext() throws Exception {
        VueTaskExecutionContext first = register(13, 1);
        VueTaskExecutionContext second = register(13, 2);
        CompletableFuture<ChatResponse> firstResult = start(first, "attempt-one");
        PendingResponse firstResponse = model.next();
        CompletableFuture<ChatResponse> secondResult = start(second, "attempt-two");
        PendingResponse secondResponse = model.next();
        replyWithWrite(secondResponse, "attempt-two");
        secondResult.get(5, TimeUnit.SECONDS);
        replyWithWrite(firstResponse, "attempt-one");
        firstResult.get(5, TimeUnit.SECONDS);

        assertEquals(List.of(second, first), tool.received);
        assertEquals("attempt-one", Files.readString(first.projectDirectory().resolve("App.vue")));
        assertEquals("attempt-two", Files.readString(second.projectDirectory().resolve("App.vue")));
        assertFalse(sessions.get(first).messages().toString().contains("attempt-two"));
        assertFalse(sessions.get(second).messages().toString().contains("attempt-one"));
    }

    /** 旧任务关闭后才到达的模型回调不能写文件，也不能污染新任务的记忆。 */
    @Test
    void lateCallbackOfClosedTaskCannotWriteIntoNewTask() throws Exception {
        VueTaskExecutionContext old = register(13, 1);
        CompletableFuture<ChatResponse> oldResult = start(old, "closed-task");
        PendingResponse oldResponse = model.next();
        closeSession(old);

        VueTaskExecutionContext current = register(14, 1);
        CompletableFuture<ChatResponse> currentResult = start(current, "current-task");
        PendingResponse currentResponse = model.next();
        replyWithWrite(oldResponse, "closed-task");
        oldResult.handle((response, error) -> null).get(5, TimeUnit.SECONDS);
        assertFalse(Files.exists(old.projectDirectory().resolve("App.vue")));
        assertFalse(Files.exists(current.projectDirectory().resolve("App.vue")));

        replyWithWrite(currentResponse, "current-task");
        currentResult.get(5, TimeUnit.SECONDS);
        assertEquals("current-task", Files.readString(current.projectDirectory().resolve("App.vue")));
        assertFalse(sessions.get(current).messages().toString().contains("closed-task"));
        assertFalse(tool.received.contains(old));
    }

    /** 关闭时清除 SDK 缓存，后续访问旧上下文会被注册表拒绝，无法重新创建记忆。 */
    @Test
    void closedContextCannotRecreateEvictedMemory() throws Exception {
        VueTaskExecutionContext context = register(13, 1);
        assertNull(service.getChatMemory(context));
        CompletableFuture<ChatResponse> result = start(context, "eviction-task");
        model.reply(model.next(), AiMessage.from("done"));
        result.get(5, TimeUnit.SECONDS);
        assertSame(sessions.get(context), service.getChatMemory(context));
        closeSession(context);
        assertFalse(service.evictChatMemory(context));
        assertNull(service.getChatMemory(context));
        assertThrows(IllegalStateException.class, () -> start(context, "late-restart"));
        assertFalse(sessions.containsKey(context));
    }

    /** 在测试注册表中创建独立内存窗口，模拟按应用回灌同一份历史。 */
    private VueTaskExecutionContext register(long taskId, long attemptNo) throws IOException {
        Path project = Files.createDirectories(temporaryRoot.resolve(taskId + "/generation-" + attemptNo + "/project"));
        VueTaskExecutionContext context = new VueTaskExecutionContext(42, taskId, attemptNo, project,
                LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5));
        ChatMemory memory = new CompressingChatMemory(
                MessageWindowChatMemory.builder().id(context).maxMessages(40).build(), 2);
        memory.add(UserMessage.from("shared-history"));
        memory.add(AiMessage.from("history-reply"));
        sessions.put(context, memory);
        return context;
    }

    /** 只有注册且未超过截止时间的上下文能取得记忆。 */
    private ChatMemory requireMemory(Object memoryId) {
        if (!(memoryId instanceof VueTaskExecutionContext context)
                || !context.deadlineAt().isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
            throw new IllegalStateException("任务上下文无效或已超时");
        }
        ChatMemory memory = sessions.get(context);
        if (memory == null) {
            throw new IllegalStateException("任务执行会话已关闭");
        }
        return memory;
    }

    /** 先关闭注册表入口，再从本次调用使用的同一代理中移除记忆。 */
    private void closeSession(VueTaskExecutionContext context) {
        sessions.remove(context);
        service.evictChatMemory(context);
    }

    /** 启动 SDK 的真实流式调用，将结果或异常交给可等待的 Future。 */
    private CompletableFuture<ChatResponse> start(VueTaskExecutionContext context, String prompt) {
        CompletableFuture<ChatResponse> result = new CompletableFuture<>();
        service.generate(context, prompt).onPartialResponse(ignored -> { })
                .onCompleteResponse(result::complete).onError(result::completeExceptionally).start();
        return result;
    }

    /** 在模型回调线程发出工具调用，额外伪造的上下文字段不应覆盖 ToolMemoryId。 */
    private void replyWithWrite(PendingResponse pending, String content) throws Exception {
        ToolExecutionRequest request = ToolExecutionRequest.builder().id("write-" + content).name("write")
                .arguments("{\"relativePath\":\"App.vue\",\"content\":\"" + content
                        + "\",\"context\":{\"taskId\":999,\"projectDirectory\":\"other\"}}")
                .build();
        model.reply(pending, AiMessage.from(request));
    }

    /** 测试契约与正式 Vue 流式入口采用相同的 MemoryId 传递方式。 */
    interface ContextAiService extends ChatMemoryAccess {
        /** 使用后端上下文调用流式模型。 */
        TokenStream generate(@MemoryId VueTaskExecutionContext context,
                             @dev.langchain4j.service.UserMessage String prompt);
    }

    /** 测试工具只做最小写入，用来观察 SDK 实际注入的对象和执行线程。 */
    class RecordingTool {
        private final List<VueTaskExecutionContext> received = new CopyOnWriteArrayList<>();
        private final List<String> threads = new CopyOnWriteArrayList<>();

        /** 核验会话仍有效后，在注入的目录内写入文件。 */
        @Tool("写入测试文件")
        public String write(@P("相对路径") String relativePath, @P("文件内容") String content,
                            @ToolMemoryId VueTaskExecutionContext context) throws IOException {
            requireMemory(context);
            Path target = context.projectDirectory().resolve(relativePath).normalize();
            if (!target.startsWith(context.projectDirectory())) {
                throw new IllegalArgumentException("路径超出任务目录");
            }
            received.add(context);
            threads.add(Thread.currentThread().getName());
            Files.writeString(target, content);
            return "written";
        }
    }

    /** 保存一个等待测试主动回复的模型请求，便于确定性地安排交错和迟到回调。 */
    record PendingResponse(ChatRequest request, StreamingChatResponseHandler handler) { }

    /** 模型替身保留真实异步回调方式，工具执行和记忆管理仍全部使用 SDK。 */
    static class ControlledStreamingModel implements StreamingChatModel {
        private final ExecutorService executor = Executors.newSingleThreadExecutor(
                runnable -> new Thread(runnable, "fake-vue-model"));
        private final BlockingQueue<PendingResponse> pending = new LinkedBlockingQueue<>();

        /** 首次请求交给测试安排，收到工具结果后自动结束本轮生成。 */
        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            PendingResponse response = new PendingResponse(request, handler);
            if (request.messages().getLast() instanceof ToolExecutionResultMessage) {
                executor.execute(() -> complete(response, AiMessage.from("done")));
            } else {
                pending.add(response);
            }
        }

        /** 最多等待五秒取得首次请求，失败时直接给出测试断言。 */
        PendingResponse next() throws InterruptedException {
            PendingResponse response = pending.poll(5, TimeUnit.SECONDS);
            assertNotNull(response, "未收到模型请求");
            return response;
        }

        /** 在独立线程发送响应，使工具调用不依赖启动任务线程的 ThreadLocal。 */
        void reply(PendingResponse response, AiMessage message) throws Exception {
            executor.submit(() -> complete(response, message)).get(5, TimeUnit.SECONDS);
        }

        /** 模拟真实模型将回调异常交给错误处理器，避免测试 Future 无法结束。 */
        private void complete(PendingResponse response, AiMessage message) {
            try {
                response.handler().onCompleteResponse(ChatResponse.builder().aiMessage(message).build());
            } catch (Throwable error) {
                response.handler().onError(error);
            }
        }
    }
}
