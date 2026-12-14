package dev.langchain4j.service;

import com.gyk.webforge.ai.VueTaskExecutionManager;
import com.gyk.webforge.ai.tools.FileReadTool;
import com.gyk.webforge.ai.tools.FileWriteTool;
import com.gyk.webforge.ai.tools.VueProjectFiles;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.tool.ToolExecution;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实 AIService、TokenStream、Handler 和文件工具，仅替换模型与会话目录定位。 */
class AiServiceStreamingToolLoopTest {

    @TempDir
    Path project;

    private FileReadTool reader;
    private FileWriteTool writer;

    @BeforeEach
    void setUp() throws Exception {
        var files = new VueProjectFiles(project);
        files.write("src/App.vue", "<template>before</template>");
        var manager = mock(VueTaskExecutionManager.class);
        when(manager.withProjectFiles(any(), any())).thenAnswer(invocation ->
                invocation.<VueTaskExecutionManager.FileOperation>getArgument(1).execute(files));
        reader = new FileReadTool(manager);
        writer = new FileWriteTool(manager);
    }

    @Test
    void repeatedReadsStopBeforeFourthExecutionAndFurtherModelRequests() {
        var model = new ScriptedModel(List.of(read("1"), read("2"), read("3"), read("4"), done()));
        Trace trace = run(assistant(model));

        assertEquals(3, trace.executions.size(), "被拦截轮次不能执行工具");
        assertEquals(4, model.calls, "触发保护后不能继续请求模型");
        assertStopped(trace);
    }

    @Test
    void failedWriteDoesNotResetPreviouslyRepeatedReads() throws Exception {
        var model = new ScriptedModel(List.of(read("1"), read("2"),
                write("3", "../outside.vue", "rejected"), read("4"), read("5"), done()));
        Trace trace = run(assistant(model));

        assertEquals(4, trace.executions.size(), "失败写入不能清除先前两轮读取的记录");
        assertEquals(3, trace.executions.stream().filter(e -> e.request().name().equals("readFile")).count());
        assertEquals(1, trace.executions.stream().filter(e -> e.request().name().equals("writeFile")).count());
        assertTrue(trace.executions.get(2).result().startsWith("写入被拒绝:"), "覆盖真实工具的失败文本路径");
        assertEquals("<template>before</template>", Files.readString(project.resolve("src/App.vue")));
        assertEquals(5, model.calls);
        assertStopped(trace);
    }

    @Test
    void successfulOverwriteAllowsReadingTheChangedFileAgain() throws Exception {
        var model = new ScriptedModel(List.of(read("1"), read("2"),
                write("3", "src/App.vue", "<template>after</template>"), read("4"), read("5"), done()));
        Trace trace = run(assistant(model));

        assertEquals(5, trace.executions.size());
        assertTrue(trace.executions.get(2).result().startsWith("已覆盖已存在文件:"));
        assertTrue(trace.executions.get(3).result().contains("after"));
        assertEquals("<template>after</template>", Files.readString(project.resolve("src/App.vue")));
        assertEquals(6, model.calls);
        assertTrue(trace.errors.isEmpty());
        assertEquals(1, trace.completions);
    }

    @Test
    void totalLimitCountsRoundsAndSurvivesReplacementHandlers() throws Exception {
        List<AiMessage> responses = new ArrayList<>();
        for (int round = 1; round <= 41; round++) {
            responses.add(AiMessage.from(List.of(
                    writeRequest(round + "-a", "src/App.vue", round + "-a"),
                    writeRequest(round + "-b", "src/App.vue", round + "-b"))));
        }
        responses.add(done());
        var model = new ScriptedModel(responses);
        Trace trace = run(assistant(model));

        assertEquals(80, trace.executions.size(), "40 轮，每轮两个工具；第 41 轮都不执行");
        assertEquals("40-b", Files.readString(project.resolve("src/App.vue")));
        assertEquals(41, model.calls);
        assertStopped(trace);
        assertTrue(trace.errors.getFirst().getMessage().contains("轮次上限"));
    }

    @Test
    void separateGenerationsOnTheSameServiceDoNotShareTheGuard() {
        var model = new ScriptedModel(List.of(read("1"), read("2"), read("3"), read("4"), read("5"), done()));
        Assistant service = assistant(model);
        Trace first = run(service);
        Trace second = run(service);

        assertStopped(first);
        assertEquals(3, first.executions.size());
        assertEquals(1, second.executions.size());
        assertTrue(second.errors.isEmpty());
        assertEquals(1, second.completions);
        assertEquals(6, model.calls);
    }

    private Assistant assistant(ScriptedModel model) {
        return AiServices.builder(Assistant.class).streamingChatModel(model).tools(reader, writer).build();
    }

    private static Trace run(Assistant service) {
        Trace trace = new Trace();
        service.chat("修改页面")
                .onPartialResponse(ignored -> { })
                .onToolExecuted(trace.executions::add)
                .onCompleteResponse(ignored -> trace.completions++)
                .onError(trace.errors::add)
                .start();
        return trace;
    }

    private static void assertStopped(Trace trace) {
        assertEquals(1, trace.errors.size());
        assertInstanceOf(IllegalStateException.class, trace.errors.getFirst());
        assertEquals(0, trace.completions, "失败不能同时宣告成功");
    }

    private static AiMessage read(String id) {
        return AiMessage.from(ToolExecutionRequest.builder().id(id).name("readFile")
                .arguments("{\"relativeFilePath\":\"src/App.vue\"}").build());
    }

    private static AiMessage write(String id, String path, String content) {
        return AiMessage.from(writeRequest(id, path, content));
    }

    private static ToolExecutionRequest writeRequest(String id, String path, String content) {
        return ToolExecutionRequest.builder().id(id).name("writeFile")
                .arguments("{\"relativeFilePath\":\"" + path + "\",\"content\":\"" + content + "\"}").build();
    }

    private static AiMessage done() {
        return AiMessage.from("完成");
    }

    interface Assistant {
        TokenStream chat(String prompt);
    }

    private static class Trace {
        final List<ToolExecution> executions = new ArrayList<>();
        final List<Throwable> errors = new ArrayList<>();
        int completions;
    }

    /** 同步、有限脚本；额外模型请求立即失败，无线程、sleep 或真实模型。 */
    private static class ScriptedModel implements StreamingChatModel {
        private final Queue<AiMessage> responses;
        private int calls;

        ScriptedModel(List<AiMessage> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            calls++;
            AiMessage next = responses.poll();
            assertNotNull(next, "模型请求超出测试脚本范围");
            handler.onCompleteResponse(ChatResponse.builder().aiMessage(next).build());
        }
    }
}
