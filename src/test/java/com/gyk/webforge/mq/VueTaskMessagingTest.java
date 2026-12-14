package com.gyk.webforge.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import com.gyk.webforge.config.VueTaskMqProperties;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.core.coordinator.VueBuildCoordinator;
import com.gyk.webforge.core.coordinator.VueGenerationCoordinator;
import org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证消息契约、发送确认和消费者的同步确认边界，不连接真实 Broker。 */
class VueTaskMessagingTest {
    private final ObjectMapper json = new ObjectMapper();
    private final VueTaskMqProperties properties = new VueTaskMqProperties();
    private DefaultMQProducer producer;
    private VueGenerationTaskMapper mapper;
    private VueGenerationTask task;
    private VueTaskMessagePublisher publisher;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    /** 每例使用一个仍在有效期内的数据库排队任务。 */
    @BeforeEach
    void setUp() throws Exception {
        producer = mock(DefaultMQProducer.class);
        mapper = mock(VueGenerationTaskMapper.class);
        task = VueGenerationTask.builder().id(13L).status(VueGenerationTaskStatus.QUEUED)
                .deadlineAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5)).build();
        when(mapper.selectDispatchStage(13L)).thenAnswer(call -> switch (task.getStatus()) {
            case QUEUED, BUILD_QUEUED -> task.getStatus();
            default -> null;
        });
        when(mapper.reserveDispatch(eq(13L), any(), anyInt())).thenReturn(1);
        when(producer.send(any(Message.class), anyLong())).thenReturn(sent(SendStatus.SEND_OK));
        publisher = new VueTaskMessagePublisher(producer, mapper, json, properties, meters);
    }

    /** 两个阶段分别选主题，消息只含字符串任务 ID，不携带用户指令和磁盘路径。 */
    @Test
    void topicAndPayloadFollowDatabaseQueueState() throws Exception {
        publisher.publishQueuedTask(13);
        task.setStatus(VueGenerationTaskStatus.BUILD_QUEUED);
        publisher.publishQueuedTask(13);
        ArgumentCaptor<Message> messages = ArgumentCaptor.forClass(Message.class);
        verify(producer, times(2)).send(messages.capture(), eq(1000L));
        assertEquals(properties.getGenerationTopic(), messages.getAllValues().getFirst().getTopic());
        assertEquals(properties.getBuildTopic(), messages.getAllValues().getLast().getTopic());
        for (Message message : messages.getAllValues()) {
            assertEquals("13", json.readTree(message.getBody()).get("taskId").asText());
            assertEquals(1, json.readTree(message.getBody()).size());
            assertTrue(json.readTree(message.getBody()).get("taskId").isTextual());
        }
    }

    /** 已执行、已结束或已经过期的任务无需再发送通知。 */
    @Test
    void activeTerminalAndExpiredTasksAreNotPublished() {
        task.setStatus(VueGenerationTaskStatus.GENERATING);
        publisher.publishQueuedTask(13);
        task.setStatus(VueGenerationTaskStatus.READY);
        publisher.publishQueuedTask(13);
        task.setStatus(VueGenerationTaskStatus.QUEUED);
        when(mapper.reserveDispatch(eq(13L), any(), anyInt())).thenReturn(0);
        publisher.publishQueuedTask(13);
        publisher.publishQueuedTask(999);
        verifyNoInteractions(producer);
        assertEquals(1, meters.get("webforge.vue.dispatch").tag("outcome", "skipped").counter().count());
    }

    /** 非 SEND_OK 也属于未确认成功，接口快速通知失败时不修改已受理任务。 */
    @Test
    void uncertainSendStatusRemainsPendingForRedispatch() throws Exception {
        doReturn(sent(SendStatus.FLUSH_DISK_TIMEOUT)).when(producer).send(any(Message.class), anyLong());
        assertThrows(IllegalStateException.class, () -> publisher.publishQueuedTask(13));
        assertFalse(publisher.tryPublishQueuedTask(13));
        assertEquals(2, meters.get("webforge.vue.dispatch").tag("outcome", "failed").counter().count());
        assertEquals(VueGenerationTaskStatus.QUEUED, task.getStatus());
    }

    /** 生成消费回调没有完成前不会返回成功，完成后才发送构建通知。 */
    @Test
    void generationConsumerWaitsForCoordinatorBeforeAcknowledging() throws Exception {
        VueGenerationCoordinator generation = mock(VueGenerationCoordinator.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            started.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            task.setStatus(VueGenerationTaskStatus.BUILD_QUEUED);
            return null;
        }).when(generation).execute(13);
        var consumer = new VueGenerationTaskConsumer(generation, publisher, json);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var result = executor.submit(() -> consumer.consumeMessage(List.of(message("{\"taskId\":\"13\"}")), null));
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertFalse(result.isDone());
                verifyNoInteractions(producer);
            } finally {
                release.countDown();
            }
            assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS, result.get(5, TimeUnit.SECONDS));
        }
        verify(producer).send(org.mockito.ArgumentMatchers.<Message>argThat(
                value -> value.getTopic().equals(properties.getBuildTopic())), anyLong());
    }

    /** 构建通知失败后重投生成消息，只补发构建，已完成的 AI 阶段不会再次执行。 */
    @Test
    void generationRetryCanRepairFailedBuildHandoff() throws Exception {
        VueGenerationCoordinator generation = mock(VueGenerationCoordinator.class);
        AtomicInteger actualGeneration = new AtomicInteger();
        doAnswer(invocation -> {
            if (task.getStatus() == VueGenerationTaskStatus.QUEUED) {
                actualGeneration.incrementAndGet();
                task.setStatus(VueGenerationTaskStatus.BUILD_QUEUED);
            }
            return null;
        }).when(generation).execute(13);
        doThrow(new IllegalStateException("发送中断")).when(producer).send(any(Message.class), anyLong());
        var consumer = new VueGenerationTaskConsumer(generation, publisher, json);
        assertEquals(ConsumeConcurrentlyStatus.RECONSUME_LATER,
                consumer.consumeMessage(List.of(message("{\"taskId\":\"13\"}")), null));
        doReturn(sent(SendStatus.SEND_OK)).when(producer).send(any(Message.class), anyLong());
        assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,
                consumer.consumeMessage(List.of(message("{\"taskId\":\"13\"}")), null));
        assertEquals(1, actualGeneration.get());
    }

    /** 构建消费发生异常时请求重投，正常业务终态则由协调器返回后确认。 */
    @Test
    void buildConsumerRetriesExceptionsAndAcknowledgesNormalReturn() throws Exception {
        VueBuildCoordinator build = mock(VueBuildCoordinator.class);
        var consumer = new VueBuildTaskConsumer(build, json);
        doThrow(new IllegalStateException("数据库故障")).when(build).execute(13);
        assertEquals(ConsumeConcurrentlyStatus.RECONSUME_LATER,
                consumer.consumeMessage(List.of(message("{\"taskId\":\"13\"}")), null));
        doNothing().when(build).execute(13);
        assertEquals(ConsumeConcurrentlyStatus.CONSUME_SUCCESS,
                consumer.consumeMessage(List.of(message("{\"taskId\":\"13\"}")), null));
    }

    /** 非法消息不进入协调器，重投次数由 MQ 客户端上限控制。 */
    @Test
    void malformedMessagesNeverReachBusinessExecution() throws Exception {
        VueBuildCoordinator build = mock(VueBuildCoordinator.class);
        var consumer = new VueBuildTaskConsumer(build, json);
        for (String payload : List.of("{}", "null", "{\"taskId\":\"-1\"}", "{\"taskId\":\"9223372036854775808\"}")) {
            assertEquals(ConsumeConcurrentlyStatus.RECONSUME_LATER, consumer.consumeMessage(List.of(message(payload)), null));
        }
        verifyNoInteractions(build);
    }

    /** 消息发送中断时保留中断标记，避免吞掉容器停止信号。 */
    @Test
    void interruptedSendPreservesInterruptFlag() throws Exception {
        doThrow(new InterruptedException("停止")).when(producer).send(any(Message.class), anyLong());
        try {
            assertThrows(IllegalStateException.class, () -> publisher.publishQueuedTask(13));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    /** 创建具有明确发送状态的 SDK 结果。 */
    private SendResult sent(SendStatus status) {
        SendResult result = new SendResult();
        result.setSendStatus(status);
        return result;
    }

    /** 使用真实 SDK 消息对象提供 UTF-8 消息体。 */
    private MessageExt message(String body) {
        MessageExt message = new MessageExt();
        message.setBody(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return message;
    }
}
