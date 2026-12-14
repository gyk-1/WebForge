package com.gyk.webforge.monitor;

import lombok.extern.slf4j.Slf4j;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;

@Slf4j
public class MonitorContextHolder {

    // chat() 创建 attributes 时注入上下文用的键，listener 侧按同一个常量取
    public static final String ATTRIBUTE_KEY = "model_monitor_context";

    private static final ThreadLocal<MonitorContext> CONTEXT_HOLDER = new ThreadLocal<>();

    // 模型实例 -> 监控上下文。工厂按 appId 缓存服务，每个原型模型实例只对应一个 appId，
    // 用实例身份做键即可跨线程取回上下文，条目数等于模型实例数，不随请求增长
    private static final Map<Object, MonitorContext> MODEL_BINDINGS =
            Collections.synchronizedMap(new IdentityHashMap<>());

    /**
     * 设置当前监控上下文
     */
    public static void setContext(MonitorContext context) {
        CONTEXT_HOLDER.set(context);
    }

    /**
     * 获取当前监控上下文
     */
    public static MonitorContext getContext() {
        return CONTEXT_HOLDER.get();
    }

    /**
     * 清除当前监控上下文
     */
    public static void clearContext() {
        CONTEXT_HOLDER.remove();
    }

    /**
     * 在发起调用的线程上，把当前上下文绑定到模型实例，供 chat() 创建 attributes 时注入
     */
    public static void bindToModel(Object model) {
        MonitorContext context = CONTEXT_HOLDER.get();
        if (context != null) {
            MODEL_BINDINGS.put(model, context);
        }
    }

    /**
     * 按模型实例取回绑定的上下文，取不到返回 null
     */
    public static MonitorContext resolveForModel(Object model) {
        return MODEL_BINDINGS.get(model);
    }
}
