package com.gyk.webforge.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gyk.webforge.config.VueTaskMqProperties;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueTaskMessage;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/** 以数据库排队状态决定投递主题，发送失败不改变已经受理的任务。 */
@Component
@Slf4j
@ConditionalOnProperty(prefix = "web-forge.vue-task.mq", name = "enabled", havingValue = "true")
public class VueTaskMessagePublisher {
    private final DefaultMQProducer producer;
    private final VueGenerationTaskMapper taskMapper;
    private final ObjectMapper json;
    private final VueTaskMqProperties properties;
    private final MeterRegistry meters;

    /** 注入由 Spring 启停的原生生产者，复用项目 JSON 序列化配置。 */
    public VueTaskMessagePublisher(@Qualifier("vueTaskMqProducer") DefaultMQProducer producer,
                                    VueGenerationTaskMapper taskMapper, ObjectMapper json,
                                    VueTaskMqProperties properties, MeterRegistry meters) {
        this.producer = producer;
        this.taskMapper = taskMapper;
        this.json = json;
        this.properties = properties;
        this.meters = meters;
    }

    /** 严格投递当前排队阶段；消费者在下一阶段投递失败时必须请求消息重投。 */
    public void publishQueuedTask(long taskId) {
        if (taskId <= 0) {
            throw new IllegalArgumentException("任务 ID 必须大于零");
        }
        VueGenerationTaskStatus stage = taskMapper.selectDispatchStage(taskId);
        if (stage == null) {
            return;
        }
        if (taskMapper.reserveDispatch(taskId, stage, properties.getRedispatchIntervalSeconds()) == 0) {
            recordDispatch(stage, "skipped");
            return;
        }
        String topic = stage == VueGenerationTaskStatus.QUEUED
                ? properties.getGenerationTopic() : properties.getBuildTopic();
        try {
            Message message = new Message(topic, json.writeValueAsBytes(new VueTaskMessage(Long.toString(taskId))));
            message.setKeys(stage.name() + ":" + taskId);
            var result = producer.send(message, properties.getSendTimeoutMs());
            if (result == null || result.getSendStatus() != SendStatus.SEND_OK) {
                throw new IllegalStateException("RocketMQ 未确认消息发送成功");
            }
            recordDispatch(stage, "sent");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            recordDispatch(stage, "failed");
            throw new IllegalStateException("Vue 任务消息投递被中断", error);
        } catch (Exception error) {
            recordDispatch(stage, "failed");
            throw new IllegalStateException("Vue 任务消息投递失败，taskId=" + taskId, error);
        }
    }

    private void recordDispatch(VueGenerationTaskStatus stage, String outcome) {
        meters.counter("webforge.vue.dispatch", "stage", stage.name(), "outcome", outcome).increment();
    }

    /** 接口受理后的快速投递失败时保留任务，由补发任务再次通知 MQ。 */
    public boolean tryPublishQueuedTask(long taskId) {
        try {
            publishQueuedTask(taskId);
            return true;
        } catch (RuntimeException error) {
            log.warn("Vue 任务已受理，消息待补发，taskId={}", taskId, error);
            return false;
        }
    }
}
