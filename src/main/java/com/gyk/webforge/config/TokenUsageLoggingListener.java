package com.gyk.webforge.config;

import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.output.TokenUsage;
import lombok.extern.slf4j.Slf4j;

/**
 * 把每次模型调用的真实 token 用量打到日志里
 * 工具循环的成本是「每轮输入累加」，只看最后一轮会严重低估，所以逐轮记录
 */
@Slf4j
public class TokenUsageLoggingListener implements ChatModelListener {

    private int callIndex = 0;

    @Override
    public void onResponse(ChatModelResponseContext responseContext) {
        TokenUsage usage = responseContext.chatResponse().tokenUsage();
        int messageCount = responseContext.chatRequest().messages().size();
        callIndex++;
        if (usage == null) {
            log.info("[TOKEN] 第 {} 次调用 消息条数={} 用量未返回", callIndex, messageCount);
            return;
        }
        log.info("[TOKEN] 第 {} 次调用 消息条数={} 输入={} 输出={} 合计={}",
                callIndex, messageCount,
                usage.inputTokenCount(), usage.outputTokenCount(), usage.totalTokenCount());
    }
}
