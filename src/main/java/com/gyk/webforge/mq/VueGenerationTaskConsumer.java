package com.gyk.webforge.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gyk.webforge.model.dto.vuetask.VueTaskMessage;
import com.gyk.webforge.core.coordinator.VueGenerationCoordinator;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.message.MessageExt;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/** 生成消息同步等待协调器结束，再检查是否需要唤醒构建阶段。 */
@Component
@Slf4j
@ConditionalOnProperty(prefix = "web-forge.vue-task.mq", name = "enabled", havingValue = "true")
public class VueGenerationTaskConsumer implements MessageListenerConcurrently {
    private final VueGenerationCoordinator coordinator;
    private final VueTaskMessagePublisher publisher;
    private final ObjectMapper json;

    /** 只组合已有协调器和消息发布器，不在消费者中重复实现任务业务。 */
    public VueGenerationTaskConsumer(VueGenerationCoordinator coordinator, VueTaskMessagePublisher publisher,
                                      ObjectMapper json) {
        this.coordinator = coordinator;
        this.publisher = publisher;
        this.json = json;
    }

    /** 业务失败已落库可确认；数据库或构建通知失败返回稍后重投，重复消息由任务领取防护。 */
    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages, ConsumeConcurrentlyContext context) {
        try {
            for (MessageExt message : messages) {
                if (message.getBody() == null || message.getBody().length > 1024) {
                    throw new IllegalArgumentException("Vue 消息体无效");
                }
                long taskId = json.readValue(message.getBody(), VueTaskMessage.class).taskIdAsLong();
                coordinator.execute(taskId);
                // 即使是重投消息，只要生成已经提交 BUILD_QUEUED，就继续补发构建通知。
                publisher.publishQueuedTask(taskId);
            }
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        } catch (Exception error) {
            log.warn("Vue 生成消息处理失败，交由 MQ 重投", error);
            return ConsumeConcurrentlyStatus.RECONSUME_LATER;
        }
    }
}
