package com.gyk.webforge.ai.memory;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;

/**
 * 工具调用历史压缩装饰器：只保留最近 keepFullRounds 轮工具调用的文件正文，
 * 更早的轮次把 tool_call 参数里的 content 换成占位符、工具返回换成存根。
 * 磁盘上的项目文件是正文的唯一真相源，模型需要旧文件时通过 read_file 取回。
 */
@Slf4j
public class CompressingChatMemory implements ChatMemory {

    /**
     * 正文占位符模板，必须让模型知道内容不是空的、以及怎么取回来
     */
    private static final String CONTENT_OMITTED = "<omitted:%d 字符，需要查看请用 read_file 读取该文件>";

    private static final String RESULT_OMITTED = "（工具返回内容已省略，文件正文以磁盘为准，需要时用 read_file 读取）";

    private final ChatMemory delegate;

    private final int keepFullRounds;

    public CompressingChatMemory(ChatMemory delegate, int keepFullRounds) {
        this.delegate = delegate;
        this.keepFullRounds = keepFullRounds;
    }

    @Override
    public Object id() {
        return delegate.id();
    }

    @Override
    public void add(ChatMessage message) {
        delegate.add(message);
    }

    @Override
    public void clear() {
        delegate.clear();
    }

    /**
     * 压缩只发生在这个读取视图上：内层记忆与 Redis 持久化仍是完整原文，
     * 所以每一轮都从原文重新压缩，重复调用结果一致
     */
    @Override
    public List<ChatMessage> messages() {
        List<ChatMessage> origin = delegate.messages();
        int boundary = compressionBoundary(origin);
        if (boundary < 0) {
            return origin;
        }
        List<ChatMessage> compressed = new ArrayList<>(origin.size());
        int savedChars = 0;
        for (int index = 0; index < origin.size(); index++) {
            ChatMessage message = origin.get(index);
            if (index >= boundary) {
                compressed.add(message);
                continue;
            }
            if (message instanceof AiMessage aiMessage && aiMessage.hasToolExecutionRequests()) {
                List<ToolExecutionRequest> requests = new ArrayList<>();
                for (ToolExecutionRequest request : aiMessage.toolExecutionRequests()) {
                    ToolExecutionRequest rewritten = omitContent(request);
                    savedChars += request.arguments().length() - rewritten.arguments().length();
                    requests.add(rewritten);
                }
                compressed.add(aiMessage.text() == null
                        ? AiMessage.from(requests)
                        : AiMessage.from(aiMessage.text(), requests));
            } else if (message instanceof ToolExecutionResultMessage resultMessage) {
                savedChars += Math.max(0, resultMessage.text().length() - RESULT_OMITTED.length());
                compressed.add(ToolExecutionResultMessage.from(resultMessage.id(), resultMessage.toolName(), RESULT_OMITTED));
            } else {
                compressed.add(message);
            }
        }
        if (savedChars > 0) {
            log.info("[COMPRESS] 省略正文 {} 字符，压缩边界消息下标 {}，窗口内消息 {} 条",
                    savedChars, boundary, origin.size());
        }
        return compressed;
    }

    /**
     * @return 需要压缩的边界下标（该下标及其之后保持全文）；无需压缩时返回 -1
     */
    private int compressionBoundary(List<ChatMessage> messages) {
        List<Integer> toolRoundIndices = new ArrayList<>();
        for (int index = 0; index < messages.size(); index++) {
            if (messages.get(index) instanceof AiMessage aiMessage && aiMessage.hasToolExecutionRequests()) {
                toolRoundIndices.add(index);
            }
        }
        if (toolRoundIndices.size() <= keepFullRounds) {
            return -1;
        }
        return toolRoundIndices.get(toolRoundIndices.size() - keepFullRounds);
    }

    private ToolExecutionRequest omitContent(ToolExecutionRequest request) {
        String arguments = request.arguments();
        try {
            JSONObject jsonObject = JSONUtil.parseObj(arguments);
            if (!jsonObject.containsKey("content")) {
                return request;
            }
            String content = jsonObject.getStr("content");
            if (content == null || content.length() < 64) {
                return request;
            }
            jsonObject.set("content", String.format(CONTENT_OMITTED, content.length()));
            return ToolExecutionRequest.builder()
                    .id(request.id())
                    .name(request.name())
                    .arguments(jsonObject.toString())
                    .build();
        } catch (Exception e) {
            // 参数不是合法 JSON（例如单轮输出被截断），保持原样，宁可不省也不给模型喂坏数据
            return request;
        }
    }
}
