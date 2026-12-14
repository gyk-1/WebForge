package com.gyk.webforge.monitor;

import dev.langchain4j.model.chat.listener.ChatModelErrorContext;
import dev.langchain4j.model.chat.listener.ChatModelListener;
import dev.langchain4j.model.chat.listener.ChatModelRequestContext;
import dev.langchain4j.model.chat.listener.ChatModelResponseContext;
import dev.langchain4j.model.output.TokenUsage;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

@Component
@Slf4j
public class AiModelMonitorListener implements ChatModelListener {

    // 用于存储请求开始时间的键
    private static final String REQUEST_START_TIME_KEY = "request_start_time";

    @Resource
    private AiModelMetricsCollector aiModelMetricsCollector;

    @Override
    public void onRequest(ChatModelRequestContext requestContext) {
        // 记录请求开始时间
        requestContext.attributes().put(REQUEST_START_TIME_KEY, Instant.now());
        // 上下文由 chat() 在发起线程上放进 attributes，这里落到 attributes 里供后续回调复用
        MonitorContext context = resolveContext(requestContext.attributes());
        requestContext.attributes().put(MonitorContextHolder.ATTRIBUTE_KEY, context);
        String userId = context.getUserId();
        String appId = context.getAppId();
        // 获取模型名称
        String modelName = modelName(requestContext.chatRequest().modelName());
        // 记录请求指标
        aiModelMetricsCollector.recordRequest(userId, appId, modelName, "started");
    }

    @Override
    public void onResponse(ChatModelResponseContext responseContext) {
        Map<Object, Object> attributes = responseContext.attributes();
        MonitorContext context = resolveContext(attributes);
        String userId = context.getUserId();
        String appId = context.getAppId();
        // 流式响应的 modelName 可能缺失，统一以请求侧的参数为准
        String modelName = modelName(responseContext.chatRequest().modelName());
        // 记录成功请求
        aiModelMetricsCollector.recordRequest(userId, appId, modelName, "success");
        // 记录响应时间
        recordResponseTime(attributes, userId, appId, modelName);
        // 记录 Token 使用情况
        recordTokenUsage(responseContext, userId, appId, modelName);
    }

    @Override
    public void onError(ChatModelErrorContext errorContext) {
        Map<Object, Object> attributes = errorContext.attributes();
        MonitorContext context = resolveContext(attributes);
        String userId = context.getUserId();
        String appId = context.getAppId();
        // 获取模型名称和错误类型
        String modelName = modelName(errorContext.chatRequest().modelName());
        String errorMessage = errorContext.error().getMessage();
        // 记录失败请求
        aiModelMetricsCollector.recordRequest(userId, appId, modelName, "error");
        aiModelMetricsCollector.recordError(userId, appId, modelName, errorMessage);
        // 记录响应时间（即使是错误响应）
        recordResponseTime(attributes, userId, appId, modelName);
    }

    /**
     * 回调可能不在发起线程上，ThreadLocal 只作为 attributes 缺失时的兜底
     */
    private MonitorContext resolveContext(Map<Object, Object> attributes) {
        MonitorContext context = (MonitorContext) attributes.get(MonitorContextHolder.ATTRIBUTE_KEY);
        if (context != null) {
            return context;
        }
        MonitorContext threadLocalContext = MonitorContextHolder.getContext();
        return threadLocalContext != null ? threadLocalContext : MonitorContext.empty();
    }

    /**
     * Micrometer 的 tag 值不允许为 null
     */
    private String modelName(String modelName) {
        return modelName != null ? modelName : "unknown";
    }

    /**
     * 记录响应时间
     */
    private void recordResponseTime(Map<Object, Object> attributes, String userId, String appId, String modelName) {
        Instant startTime = (Instant) attributes.get(REQUEST_START_TIME_KEY);
        if (startTime == null) {
            return;
        }
        Duration responseTime = Duration.between(startTime, Instant.now());
        aiModelMetricsCollector.recordResponseTime(userId, appId, modelName, responseTime);
    }

    /**
     * 记录Token使用情况
     */
    private void recordTokenUsage(ChatModelResponseContext responseContext, String userId, String appId, String modelName) {
        TokenUsage tokenUsage = responseContext.chatResponse().metadata().tokenUsage();
        if (tokenUsage != null) {
            aiModelMetricsCollector.recordTokenUsage(userId, appId, modelName, "input", tokenCount(tokenUsage.inputTokenCount()));
            aiModelMetricsCollector.recordTokenUsage(userId, appId, modelName, "output", tokenCount(tokenUsage.outputTokenCount()));
            aiModelMetricsCollector.recordTokenUsage(userId, appId, modelName, "total", tokenCount(tokenUsage.totalTokenCount()));
        }
    }

    private long tokenCount(Integer tokenCount) {
        return tokenCount != null ? tokenCount : 0L;
    }
}
