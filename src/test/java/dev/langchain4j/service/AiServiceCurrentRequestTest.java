package dev.langchain4j.service;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;

/** 历史行为补测：检查实际模型请求，而非仅检查底层记忆。 */
class AiServiceCurrentRequestTest {

    @Test
    void restoresEvictedRequestAfterTheSystemMessage() {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(3);
        var model = new ScriptedModel(List.of(read("1"), done()), memory);
        SystemAssistant assistant = AiServices.builder(SystemAssistant.class).streamingChatModel(model)
                .chatMemoryProvider(ignored -> memory).tools(new ReadTool()).build();

        run(assistant.chat("first", "把首页按钮改成蓝色"));

        assertFalse(model.memorySnapshots.get(1).contains(UserMessage.from("把首页按钮改成蓝色")),
                "下一次模型请求发出时，底层记忆必须已经淘汰目标");
        List<ChatMessage> nextRequest = model.requests.get(1);
        assertInstanceOf(SystemMessage.class, nextRequest.getFirst());
        assertEquals(UserMessage.from("把首页按钮改成蓝色"), nextRequest.get(1));
        assertCurrentRequestOnce(nextRequest, "把首页按钮改成蓝色");
        assertToolPairing(nextRequest);
    }

    @Test
    void restoresEvictedRequestWithoutASystemMessage() {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(2);
        var model = new ScriptedModel(List.of(read("1"), done()), memory);
        Assistant assistant = assistant(model, ignored -> memory);

        run(assistant.chat("first", "保留页脚"));

        assertFalse(model.memorySnapshots.get(1).contains(UserMessage.from("保留页脚")));
        List<ChatMessage> nextRequest = model.requests.get(1);
        assertEquals(UserMessage.from("保留页脚"), nextRequest.getFirst());
        assertCurrentRequestOnce(nextRequest, "保留页脚");
        assertToolPairing(nextRequest);
    }

    @Test
    void doesNotDuplicateARequestStillPresentInMemory() {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(20);
        var model = new ScriptedModel(List.of(read("1"), done()), memory);

        run(assistant(model, ignored -> memory).chat("first", "保持浅色主题"));

        assertTrue(model.memorySnapshots.get(1).contains(UserMessage.from("保持浅色主题")), "本例应覆盖未淘汰路径");
        assertCurrentRequestOnce(model.requests.get(1), "保持浅色主题");
    }

    @Test
    void keepsTheRequestAndToolPairsAcrossSuccessiveToolRounds() {
        ChatMemory memory = MessageWindowChatMemory.withMaxMessages(2);
        var model = new ScriptedModel(List.of(read("1"), read("2"), done()), memory);

        run(assistant(model, ignored -> memory).chat("first", "保持移动端布局"));

        assertEquals(3, model.requests.size());
        for (int index = 1; index < model.requests.size(); index++) {
            assertFalse(model.memorySnapshots.get(index).contains(UserMessage.from("保持移动端布局")));
            assertCurrentRequestOnce(model.requests.get(index), "保持移动端布局");
            assertToolPairing(model.requests.get(index));
        }
    }

    @Test
    void separateMemoryIdsDoNotRestoreAnotherGenerationsRequest() {
        Map<Object, ChatMemory> memories = new HashMap<>();
        var model = new ScriptedModel(List.of(read("1"), done(), read("2"), done()));
        Assistant assistant = assistant(model, id -> memories.computeIfAbsent(id,
                ignored -> MessageWindowChatMemory.withMaxMessages(2)));

        run(assistant.chat("first", "第一轮目标：蓝色按钮"));
        run(assistant.chat("second", "第二轮目标：红色标题"));

        assertEquals(4, model.requests.size());
        assertCurrentRequestOnce(model.requests.get(1), "第一轮目标：蓝色按钮");
        assertCurrentRequestOnce(model.requests.get(3), "第二轮目标：红色标题");
        assertFalse(model.requests.get(1).contains(UserMessage.from("第二轮目标：红色标题")));
        assertFalse(model.requests.get(3).contains(UserMessage.from("第一轮目标：蓝色按钮")));
    }

    private static Assistant assistant(ScriptedModel model, dev.langchain4j.memory.chat.ChatMemoryProvider memories) {
        return AiServices.builder(Assistant.class).streamingChatModel(model)
                .chatMemoryProvider(memories).tools(new ReadTool()).build();
    }

    private static void run(TokenStream stream) {
        List<Throwable> errors = new ArrayList<>();
        List<ChatResponse> completions = new ArrayList<>();
        stream.onPartialResponse(ignored -> { }).onCompleteResponse(completions::add).onError(errors::add).start();
        assertTrue(errors.isEmpty(), () -> "生成失败：" + errors);
        assertEquals(1, completions.size());
    }

    private static void assertCurrentRequestOnce(List<ChatMessage> messages, String prompt) {
        assertEquals(1, messages.stream().filter(message -> message.equals(UserMessage.from(prompt))).count());
        assertEquals(1, messages.stream().filter(UserMessage.class::isInstance).count(), "本例没有其他历史用户消息");
    }

    private static void assertToolPairing(List<ChatMessage> messages) {
        int results = 0;
        for (int index = 0; index < messages.size(); index++) {
            if (messages.get(index) instanceof ToolExecutionResultMessage result) {
                results++;
                assertTrue(messages.subList(0, index).stream().anyMatch(message ->
                        message instanceof AiMessage ai && ai.hasToolExecutionRequests()
                                && ai.toolExecutionRequests().stream().anyMatch(call -> call.id().equals(result.id()))),
                        "工具结果必须有先行配对的调用：" + result.id());
            }
        }
        assertTrue(results > 0, "必须实际经过工具轮次");
    }

    private static AiMessage read(String id) {
        return AiMessage.from(ToolExecutionRequest.builder().id(id).name("readFile")
                .arguments("{\"relativeFilePath\":\"src/App.vue\"}").build());
    }

    private static AiMessage done() {
        return AiMessage.from("完成");
    }

    interface Assistant {
        TokenStream chat(@MemoryId String memoryId, @dev.langchain4j.service.UserMessage String prompt);
    }

    interface SystemAssistant {
        @dev.langchain4j.service.SystemMessage("固定系统规则")
        TokenStream chat(@MemoryId String memoryId, @dev.langchain4j.service.UserMessage String prompt);
    }

    static class ReadTool {
        @Tool("读取文件")
        public String readFile(@P("项目相对路径") String relativeFilePath) {
            return "已读取 " + relativeFilePath + ":\n<template>example</template>";
        }
    }

    private static class ScriptedModel implements StreamingChatModel {
        private final Queue<AiMessage> responses;
        private final List<List<ChatMessage>> requests = new ArrayList<>();
        private final List<List<ChatMessage>> memorySnapshots = new ArrayList<>();
        private final ChatMemory observedMemory;

        ScriptedModel(List<AiMessage> responses) {
            this(responses, null);
        }

        ScriptedModel(List<AiMessage> responses, ChatMemory observedMemory) {
            this.responses = new ArrayDeque<>(responses);
            this.observedMemory = observedMemory;
        }

        @Override
        public void doChat(ChatRequest request, StreamingChatResponseHandler handler) {
            requests.add(List.copyOf(request.messages()));
            if (observedMemory != null) {
                memorySnapshots.add(List.copyOf(observedMemory.messages()));
            }
            AiMessage response = responses.poll();
            assertNotNull(response, "模型请求超出预定脚本");
            handler.onCompleteResponse(ChatResponse.builder().aiMessage(response).build());
        }
    }
}
