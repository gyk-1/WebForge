package com.gyk.webforge.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gyk.webforge.model.dto.vuetask.VueTaskMessage;
import com.gyk.webforge.core.coordinator.VueBuildCoordinator;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.consumer.listener.MessageListenerConcurrently;
import org.apache.rocketmq.common.message.MessageExt;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;

/** 构建消费者只负责解析通知、等待协调器完成及返回 MQ 消费结果。 */
@Component
@Slf4j
@ConditionalOnProperty(prefix = "web-forge.vue-task.mq", name = "enabled", havingValue = "true")
public class VueBuildTaskConsumer implements MessageListenerConcurrently {
    private final VueBuildCoordinator coordinator;
    private final ObjectMapper json;

    /** 注入已有构建协调器，消费者线程本身就是受控的构建执行线程。 */
    public VueBuildTaskConsumer(VueBuildCoordinator coordinator, ObjectMapper json) {
        this.coordinator = coordinator;
        this.json = json;
    }

    /** 等待构建和结果回写结束才确认，临时异常重投，业务终态由任务表保存。 */
    @Override
    public ConsumeConcurrentlyStatus consumeMessage(List<MessageExt> messages, ConsumeConcurrentlyContext context) {
        try {
            for (MessageExt message : messages) {
                if (message.getBody() == null || message.getBody().length > 1024) {
                    throw new IllegalArgumentException("Vue 消息体无效");
                }
                coordinator.execute(json.readValue(message.getBody(), VueTaskMessage.class).taskIdAsLong());
            }
            return ConsumeConcurrentlyStatus.CONSUME_SUCCESS;
        } catch (Exception error) {
            log.warn("Vue 构建消息处理失败，交由 MQ 重投", error);
            return ConsumeConcurrentlyStatus.RECONSUME_LATER;
        }
    }
}
