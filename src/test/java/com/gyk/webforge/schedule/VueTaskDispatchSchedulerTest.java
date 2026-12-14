package com.gyk.webforge.schedule;

import com.gyk.webforge.config.VueTaskMqProperties;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.mq.VueTaskMessagePublisher;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.Mockito.*;

class VueTaskDispatchSchedulerTest {

    /** 小批次按 ID 向后推进，扫描到末尾再回绕，避免一直补发最前面的任务。 */
    @Test
    void cursorAdvancesAndWrapsForEachQueue() {
        VueGenerationTaskMapper mapper = mock(VueGenerationTaskMapper.class);
        VueTaskMessagePublisher publisher = mock(VueTaskMessagePublisher.class);
        VueTaskMqProperties properties = new VueTaskMqProperties();
        properties.setDispatchBatchSize(1);
        when(mapper.selectQueuedTaskIds(VueGenerationTaskStatus.QUEUED, 0, 1)).thenReturn(List.of(13L));
        when(mapper.selectQueuedTaskIds(VueGenerationTaskStatus.QUEUED, 13, 1)).thenReturn(List.of(14L));
        when(publisher.tryPublishQueuedTask(anyLong())).thenReturn(true);
        var scheduler = new VueTaskDispatchScheduler(mapper, publisher, properties);
        scheduler.dispatchQueuedTasks();
        scheduler.dispatchQueuedTasks();
        scheduler.dispatchQueuedTasks();
        var order = inOrder(publisher);
        order.verify(publisher).tryPublishQueuedTask(13);
        order.verify(publisher).tryPublishQueuedTask(14);
        order.verify(publisher).tryPublishQueuedTask(13);
    }

    /** 生成主题发送失败，不妨碍本轮继续补发构建主题。 */
    @Test
    void failedGenerationSendDoesNotBlockBuildQueue() {
        VueGenerationTaskMapper mapper = mock(VueGenerationTaskMapper.class);
        VueTaskMessagePublisher publisher = mock(VueTaskMessagePublisher.class);
        VueTaskMqProperties properties = new VueTaskMqProperties();
        when(mapper.selectQueuedTaskIds(VueGenerationTaskStatus.QUEUED, 0, 32)).thenReturn(List.of(13L, 14L));
        when(mapper.selectQueuedTaskIds(VueGenerationTaskStatus.BUILD_QUEUED, 0, 32)).thenReturn(List.of(15L));
        when(publisher.tryPublishQueuedTask(13)).thenReturn(false);
        when(publisher.tryPublishQueuedTask(15)).thenReturn(true);
        new VueTaskDispatchScheduler(mapper, publisher, properties).dispatchQueuedTasks();
        verify(publisher).tryPublishQueuedTask(13);
        verify(publisher, never()).tryPublishQueuedTask(14);
        verify(publisher).tryPublishQueuedTask(15);
    }

    /** 单轮数据库异常被隔离，下轮仍可继续扫描。 */
    @Test
    void laterSweepCanRecoverFromDatabaseFailure() {
        VueGenerationTaskMapper mapper = mock(VueGenerationTaskMapper.class);
        VueTaskMessagePublisher publisher = mock(VueTaskMessagePublisher.class);
        VueTaskMqProperties properties = new VueTaskMqProperties();
        when(mapper.selectQueuedTaskIds(VueGenerationTaskStatus.QUEUED, 0, 32))
                .thenThrow(new IllegalStateException("短暂故障")).thenReturn(List.of(13L));
        var scheduler = new VueTaskDispatchScheduler(mapper, publisher, properties);
        scheduler.dispatchQueuedTasks();
        scheduler.dispatchQueuedTasks();
        verify(publisher).tryPublishQueuedTask(13);
    }
}
