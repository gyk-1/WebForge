package com.gyk.webforge.ai.memory;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.memory.ChatMemory;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * 压缩装饰器的离线单测：重点是省 token 的同时不能破坏 tool_call 配对（破坏配对模型直接 400）
 */
class CompressingChatMemoryTest {

    /**
     * 只存不改的内存版记忆，用来模拟真实的 MessageWindowChatMemory
     */
    private static class InMemoryChatMemory implements ChatMemory {
        private final List<ChatMessage> messages = new ArrayList<>();

        @Override
        public Object id() {
            return 1L;
        }

        @Override
        public void add(ChatMessage message) {
            messages.add(message);
        }

        @Override
        public List<ChatMessage> messages() {
            return new ArrayList<>(messages);
        }

        @Override
        public void clear() {
            messages.clear();
        }
    }

    private static String argsOf(String path, String content) {
        return "{\"relativeFilePath\":\"" + path + "\",\"content\":\"" + content + "\"}";
    }

    /**
     * 构造 3 轮工具调用的历史：消息下标为 System=0, User=1, 之后每轮 AiMessage/ToolResult 各一条
     */
    private InMemoryChatMemory threeRoundsDelegate() {
        InMemoryChatMemory delegate = new InMemoryChatMemory();
        delegate.add(SystemMessage.from("你是前端架构师"));
        delegate.add(UserMessage.from("做一个博客"));
        for (int i = 1; i <= 3; i++) {
            String id = "call_" + i;
            delegate.add(AiMessage.from(ToolExecutionRequest.builder()
                    .id(id)
                    .name("writeFile")
                    .arguments(argsOf("src/Page" + i + ".vue", "正文" + i + "-" + "x".repeat(200)))
                    .build()));
            delegate.add(ToolExecutionResultMessage.from(
                    ToolExecutionRequest.builder().id(id).name("writeFile").build(),
                    "文件写入成功: src/Page" + i + ".vue"));
        }
        return delegate;
    }

    @Test
    void roundsWithinKeepWindowStayUntouched() {
        List<ChatMessage> messages = new CompressingChatMemory(threeRoundsDelegate(), 3).messages();
        Assertions.assertEquals("你是前端架构师", ((SystemMessage) messages.get(0)).text());
        Assertions.assertTrue(toolArguments(messages, 2).contains("正文1"));
    }

    @Test
    void onlyLatestRoundKeepsFullContent() {
        List<ChatMessage> messages = new CompressingChatMemory(threeRoundsDelegate(), 1).messages();
        // 前两轮正文省略、第三轮保留；文件名保留，模型仍知道写过哪些文件
        Assertions.assertTrue(toolArguments(messages, 2).contains("<omitted:"));
        Assertions.assertTrue(toolArguments(messages, 4).contains("<omitted:"));
        Assertions.assertTrue(toolArguments(messages, 6).contains("正文3"));
        Assertions.assertTrue(toolArguments(messages, 2).contains("src/Page1.vue"));
        // 旧的工具返回换成存根
        Assertions.assertTrue(((ToolExecutionResultMessage) messages.get(3)).text().contains("已省略"));
        Assertions.assertFalse(((ToolExecutionResultMessage) messages.get(7)).text().contains("已省略"));
    }

    @Test
    void toolCallPairingAndIdentityArePreserved() {
        List<ChatMessage> messages = new CompressingChatMemory(threeRoundsDelegate(), 1).messages();
        for (int index = 0; index < messages.size(); index++) {
            if (messages.get(index) instanceof ToolExecutionResultMessage result) {
                // 每条工具结果都必须能在它前面找到同 id 的 tool_call
                boolean matched = false;
                for (int before = 0; before < index; before++) {
                    if (messages.get(before) instanceof AiMessage aiMessage && aiMessage.hasToolExecutionRequests()
                            && aiMessage.toolExecutionRequests().stream()
                            .anyMatch(request -> request.id().equals(result.id()))) {
                        matched = true;
                        break;
                    }
                }
                Assertions.assertTrue(matched, "工具结果 " + result.id() + " 失去了配对的 tool_call");
                Assertions.assertEquals("writeFile", result.toolName());
            }
        }
    }

    @Test
    void systemAndUserMessagesAreNeverCompressedAndNothingIsDeleted() {
        List<ChatMessage> messages = new CompressingChatMemory(threeRoundsDelegate(), 1).messages();
        Assertions.assertEquals("你是前端架构师", ((SystemMessage) messages.get(0)).text());
        Assertions.assertEquals("做一个博客", ((UserMessage) messages.get(1)).singleText());
        // 只换内容不删消息
        Assertions.assertEquals(8, messages.size());
    }

    @Test
    void compressionIsIdempotentAndDoesNotTouchUnderlyingMemory() {
        InMemoryChatMemory delegate = threeRoundsDelegate();
        CompressingChatMemory memory = new CompressingChatMemory(delegate, 1);
        Assertions.assertEquals(memory.messages().toString(), memory.messages().toString());
        // 内层记忆必须仍是原文，否则 Redis 里的对话真相被污染
        Assertions.assertTrue(toolArguments(delegate.messages(), 2).contains("正文1"));
    }

    @Test
    void malformedArgumentsAreKeptAsIs() {
        // 模拟单轮输出被 maxTokens 截断后的半截 JSON：宁可不省，也不给模型喂坏数据
        String halfJson = "{\"relativeFilePath\":\"src/Broken.vue\",\"content\":\"<template>没有结尾";
        InMemoryChatMemory delegate = new InMemoryChatMemory();
        delegate.add(SystemMessage.from("sys"));
        for (int i = 1; i <= 3; i++) {
            String id = "call_" + i;
            delegate.add(AiMessage.from(ToolExecutionRequest.builder()
                    .id(id).name("writeFile").arguments(halfJson).build()));
            delegate.add(ToolExecutionResultMessage.from(
                    ToolExecutionRequest.builder().id(id).name("writeFile").build(), "ok"));
        }
        List<ChatMessage> messages = new CompressingChatMemory(delegate, 1).messages();
        // 下标 1 是第一条 AiMessage（这里没有 UserMessage）
        Assertions.assertEquals(halfJson, toolArguments(messages, 1));
    }

    @Test
    void shortContentIsNotCompressed() {
        // 正文短于阈值时省略反而更长，保持原样
        String id = "call_short";
        InMemoryChatMemory delegate = new InMemoryChatMemory();
        delegate.add(SystemMessage.from("sys"));
        for (int i = 1; i <= 3; i++) {
            String arguments = i == 1 ? argsOf("src/Small.vue", "很小") : argsOf("src/Big" + i + ".vue", "y".repeat(300));
            delegate.add(AiMessage.from(ToolExecutionRequest.builder()
                    .id(id + i).name("writeFile").arguments(arguments).build()));
            delegate.add(ToolExecutionResultMessage.from(
                    ToolExecutionRequest.builder().id(id + i).name("writeFile").build(), "ok"));
        }
        List<ChatMessage> messages = new CompressingChatMemory(delegate, 1).messages();
        Assertions.assertTrue(toolArguments(messages, 1).contains("很小"));
    }

    private String toolArguments(List<ChatMessage> messages, int index) {
        return ((AiMessage) messages.get(index)).toolExecutionRequests().get(0).arguments();
    }
}
