package com.gyk.webforge.schedule;

import com.gyk.webforge.config.VueTaskMqProperties;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.mq.VueTaskMessagePublisher;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** 只补发未过期排队任务的 MQ 通知，不直接领取或执行 AI、npm。 */
@Component
@Slf4j
@ConditionalOnProperty(prefix = "web-forge.vue-task.mq", name = "enabled", havingValue = "true")
public class VueTaskDispatchScheduler {
    private final VueGenerationTaskMapper taskMapper;
    private final VueTaskMessagePublisher publisher;
    private final VueTaskMqProperties properties;
    private final Map<VueGenerationTaskStatus, Long> cursors = new EnumMap<>(VueGenerationTaskStatus.class);

    /** 每个排队阶段分别保存游标，防止旧任务反复占满一批补发名额。 */
    public VueTaskDispatchScheduler(VueGenerationTaskMapper taskMapper, VueTaskMessagePublisher publisher,
                                      VueTaskMqProperties properties) {
        this.taskMapper = taskMapper;
        this.publisher = publisher;
        this.properties = properties;
    }

    /** 每轮分阶段查询一批任务，发送失败即结束该阶段，本轮仍尝试另外一个阶段。 */
    @Scheduled(initialDelayString = "${web-forge.vue-task.mq.dispatch-fixed-delay-ms:5000}",
            fixedDelayString = "${web-forge.vue-task.mq.dispatch-fixed-delay-ms:5000}")
    public synchronized void dispatchQueuedTasks() {
        for (VueGenerationTaskStatus stage : List.of(VueGenerationTaskStatus.QUEUED, VueGenerationTaskStatus.BUILD_QUEUED)) {
            try {
                long cursor = cursors.getOrDefault(stage, 0L);
                List<Long> ids = taskMapper.selectQueuedTaskIds(stage, cursor, properties.getDispatchBatchSize());
                if (ids.isEmpty() && cursor > 0) {
                    cursors.put(stage, 0L);
                    ids = taskMapper.selectQueuedTaskIds(stage, 0, properties.getDispatchBatchSize());
                }
                for (Long id : ids) {
                    cursors.put(stage, id);
                    if (!publisher.tryPublishQueuedTask(id)) {
                        break;
                    }
                }
            } catch (RuntimeException error) {
                log.warn("Vue 排队消息补发失败，等待下轮处理，stage={}", stage, error);
            }
        }
    }
}
