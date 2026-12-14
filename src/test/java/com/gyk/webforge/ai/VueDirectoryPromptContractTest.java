package com.gyk.webforge.ai;

import cn.hutool.json.JSONUtil;
import com.gyk.webforge.ai.model.message.ToolExecutedMessage;
import com.gyk.webforge.ai.tools.FileDirReadTool;
import com.gyk.webforge.ai.tools.FileReadTool;
import com.gyk.webforge.ai.tools.FileWriteTool;
import com.gyk.webforge.ai.tools.VueProjectFiles;
import com.gyk.webforge.core.handler.JsonMessageStreamHandler;
import com.gyk.webforge.model.dto.vuetask.VueTaskStreamResult;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.tool.ToolExecution;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/** 验证资源加载、目录/读取/写入和事件处理接线；脚本不评估模型是否遵守 Prompt。 */
class VueDirectoryPromptContractTest {

    @TempDir
    Path project;

    @Test
    void actualVueProxyLoadsPromptAndCanCreateAConfirmedMissingReferencedPage() throws Exception {
        var files = new VueProjectFiles(project);
        files.write("src/router/index.js", "import Reports from '../pages/Reports.vue';\nexport default Reports;");
        files.write("src/pages/Home.vue", "<template>home</template>");
        var manager = mock(VueTaskExecutionManager.class);
        when(manager.withProjectFiles(any(), any())).thenAnswer(invocation ->
                invocation.<VueTaskExecutionManager.FileOperation>getArgument(1).execute(files));
        var model = new ScriptedModel(List.of(
                tool("1", "readDir", Map.of("relativeDirPath", "src/pages")),
                tool("2", "readFile", Map.of("relativeFilePath", "src/pages/Reports.vue")),
                tool("3", "writeFile", Map.of("relativeFilePath", "src/pages/Reports.vue",
                        "content", "<template>reports</template>")), AiMessage.from("完成")));
        ChatModel unusedModel = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                throw new AssertionError("本测试不能调用同步模型");
            }
        };
        AiCodeGeneratorService service = AiServices.builder(AiCodeGeneratorService.class)
                .chatModel(unusedModel).streamingChatModel(model)
                .chatMemoryProvider(ignored -> MessageWindowChatMemory.withMaxMessages(20))
                .tools(new FileDirReadTool(manager), new FileReadTool(manager), new FileWriteTool(manager)).build();
        List<ToolExecution> executions = new ArrayList<>();
        List<Throwable> errors = new ArrayList<>();
        List<ChatResponse> completions = new ArrayList<>();

        service.generateVueProjectCodeStream(42L, "补齐本轮路由计划中的报表页面")
                .onPartialResponse(ignored -> { }).onToolExecuted(executions::add)
                .onError(errors::add).onCompleteResponse(completions::add).start();

        assertTrue(errors.isEmpty(), () -> "生成接线异常：" + errors);
        assertEquals(1, completions.size());
        assertEquals(4, model.requests.size());
        assertEquals(3, executions.size());
        SystemMessage system = assertInstanceOf(SystemMessage.class, model.requests.getFirst().messages().getFirst());
        try (var resource = getClass().getClassLoader().getResourceAsStream("prompt/codegen-vue-project-system-prompt.txt")) {
            assertNotNull(resource);
            String source = new String(resource.readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(source.replace("\r\n", "\n").strip(), system.text().replace("\r\n", "\n").strip(),
                    "必须核对实际发送的系统消息加载了目标资源");
        }
        assertTrue(model.requests.getFirst().toolSpecifications().stream().map(spec -> spec.name()).toList()
                .containsAll(List.of("readDir", "readFile", "writeFile")));
        assertTrue(executions.get(0).result().contains("src/pages/Home.vue"));
        assertFalse(executions.get(0).result().contains("src/pages/Reports.vue"));
        assertTrue(executions.get(1).result().contains("文件不存在"));
        assertTrue(executions.get(2).result().startsWith("文件写入成功:"));
        assertEquals("<template>reports</template>", Files.readString(project.resolve("src/pages/Reports.vue")));
        assertEquals("<template>home</template>", Files.readString(project.resolve("src/pages/Home.vue")));

        List<VueTaskStreamResult> summaries = new ArrayList<>();
        List<String> display = new JsonMessageStreamHandler().handleEvents(Flux.fromIterable(executions)
                .map(execution -> JSONUtil.toJsonStr(new ToolExecutedMessage(execution))), summaries::add)
                .collectList().block();
        assertNotNull(display);
        assertFalse(String.join("", display).contains("[工具未成功] 查看目录"));
        assertTrue(String.join("", display).contains("文件不存在"), "确认缺失的读取失败仍应可观察");
        assertTrue(summaries.getFirst().successfulMutationSeen());
    }

    private static AiMessage tool(String id, String name, Map<String, String> arguments) {
        return AiMessage.from(ToolExecutionRequest.builder().id(id).name(name)
                .arguments(JSONUtil.toJsonStr(arguments)).build());
    }

    private static class ScriptedModel implements StreamingChatModel {
        private final Queue<AiMessage> responses;
        private final List<ChatRequest> requests = new ArrayList<>();

        ScriptedModel(List<AiMessage> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            requests.add(request);
            AiMessage response = responses.poll();
            assertNotNull(response, "不得超出预定模型调用次数");
            handler.onCompleteResponse(ChatResponse.builder().aiMessage(response).build());
        }
    }
}
