package com.gyk.webforge.config;

import io.micrometer.core.instrument.MeterRegistry;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import com.gyk.webforge.mq.VueBuildTaskConsumer;
import com.gyk.webforge.mq.VueGenerationTaskConsumer;
import org.apache.rocketmq.client.consumer.DefaultMQPushConsumer;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.consumer.ConsumeFromWhere;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** 显式开启后才创建 MQ 客户端，关闭时不会连接 NameServer 或启动消费者。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(VueTaskMqProperties.class)
@ConditionalOnProperty(prefix = "web-forge.vue-task.mq", name = "enabled", havingValue = "true")
@EnableScheduling
public class VueTaskMqConfig {
    private final VueTaskMqProperties properties;

    /** MQ 依赖超时收尾释放过期任务，缺少该配置时拒绝启动。 */
    public VueTaskMqConfig(VueTaskMqProperties properties,
                            @Value("${web-forge.vue-task.timeout-sweep.enabled:false}") boolean timeoutSweepEnabled) {
        properties.validate();
        if (!timeoutSweepEnabled) {
            throw new IllegalStateException("开启 Vue MQ 必须同时开启 web-forge.vue-task.timeout-sweep.enabled");
        }
        this.properties = properties;
    }

    /** 生产者只做一次有界同步发送，失败交给任务补发，关闭容器时释放客户端。 */
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public DefaultMQProducer vueTaskMqProducer() {
        DefaultMQProducer producer = new DefaultMQProducer(properties.getProducerGroup());
        producer.setNamesrvAddr(properties.getNameServer());
        producer.setSendMsgTimeout(properties.getSendTimeoutMs());
        producer.setRetryTimesWhenSendFailed(0);
        producer.setVipChannelEnabled(false);
        return producer;
    }

    /** 补发可能等待网络，使用两个调度线程避免阻塞超时收尾。 */
    @Bean
    public ThreadPoolTaskScheduler vueTaskMqScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(2);
        scheduler.setThreadNamePrefix("vue-task-schedule-");
        scheduler.setRemoveOnCancelPolicy(true);
        return scheduler;
    }

    /** 生成消费者并发数独立配置，消费超时必须晚于生成阶段截止时间。 */
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public DefaultMQPushConsumer vueTaskGenerationMqConsumer(VueGenerationTaskConsumer listener,
            @Value("${web-forge.vue-task.generation-timeout-seconds:300}") int taskTimeoutSeconds, MeterRegistry meters) throws Exception {
        DefaultMQPushConsumer consumer = new DefaultMQPushConsumer(properties.getGenerationGroup());
        consumer.setNamesrvAddr(properties.getNameServer());
        consumer.setConsumeThreadMin(properties.getGenerationConcurrency());
        consumer.setConsumeThreadMax(properties.getGenerationConcurrency());
        consumer.setConsumeMessageBatchMaxSize(1);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setConsumeTimeout(consumeTimeoutMinutes(taskTimeoutSeconds));
        consumer.setMaxReconsumeTimes(properties.getMaxReconsumeTimes());
        consumer.setAwaitTerminationMillisWhenShutdown(10000);
        consumer.setVipChannelEnabled(false);
        consumer.subscribe(properties.getGenerationTopic(), "*");
        consumer.registerMessageListener(observe("generation", listener, meters));
        return consumer;
    }

    /** 构建消费者等待同步构建完成后确认消息，不额外启动无界后台线程。 */
    @Bean(initMethod = "start", destroyMethod = "shutdown")
    public DefaultMQPushConsumer vueTaskBuildMqConsumer(VueBuildTaskConsumer listener,
            @Value("${web-forge.vue-task.build-timeout-seconds:480}") int taskTimeoutSeconds, MeterRegistry meters) throws Exception {
        DefaultMQPushConsumer consumer = new DefaultMQPushConsumer(properties.getBuildGroup());
        consumer.setNamesrvAddr(properties.getNameServer());
        consumer.setConsumeThreadMin(properties.getBuildConcurrency());
        consumer.setConsumeThreadMax(properties.getBuildConcurrency());
        consumer.setConsumeMessageBatchMaxSize(1);
        consumer.setConsumeFromWhere(ConsumeFromWhere.CONSUME_FROM_FIRST_OFFSET);
        consumer.setConsumeTimeout(consumeTimeoutMinutes(taskTimeoutSeconds));
        consumer.setMaxReconsumeTimes(properties.getMaxReconsumeTimes());
        consumer.setAwaitTerminationMillisWhenShutdown(10000);
        consumer.setVipChannelEnabled(false);
        consumer.subscribe(properties.getBuildTopic(), "*");
        consumer.registerMessageListener(observe("build", listener, meters));
        return consumer;
    }

    /** 每条送达分别计数，结果表示监听器的本次决定，重复发送的新消息仍属于首次投递。 */
    private static MessageListenerConcurrently observe(String stage, MessageListenerConcurrently listener, MeterRegistry meters) {
        return (messages, context) -> {
            var result = ConsumeConcurrentlyStatus.RECONSUME_LATER;
            try {
                result = listener.consumeMessage(messages, context);
                return result;
            } finally {
                String outcome = result == ConsumeConcurrentlyStatus.CONSUME_SUCCESS ? "ack" : "retry";
                for (var message : messages) {
                    meters.counter("webforge.vue.mq.deliveries", "stage", stage, "outcome", outcome,
                            "delivery", message.getReconsumeTimes() > 0 ? "redelivery" : "first").increment();
                }
            }
        };
    }

    /** 客户端按分钟设置消费超时，在任务执行预算之外预留至少一分钟收尾时间。 */
    private static long consumeTimeoutMinutes(int taskTimeoutSeconds) {
        if (taskTimeoutSeconds <= 0) {
            throw new IllegalStateException("Vue 任务执行时间必须大于零");
        }
        return (taskTimeoutSeconds + 119L) / 60;
    }
}
