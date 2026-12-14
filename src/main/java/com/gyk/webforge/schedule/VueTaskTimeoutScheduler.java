package com.gyk.webforge.schedule;

import com.gyk.webforge.service.VueGenerationTaskService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

/** 定期调用任务服务，处理已经超过阶段截止时间的 Vue 任务。 */
@Slf4j
public class VueTaskTimeoutScheduler {

    private final VueGenerationTaskService taskService;
    private final int batchSize;

    /** 固定本轮处理上限，配置错误时在创建调度器阶段报错。 */
    public VueTaskTimeoutScheduler(VueGenerationTaskService taskService, int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("Vue 超时收尾批次大小必须大于零");
        }
        this.taskService = taskService;
        this.batchSize = batchSize;
    }

    /** 每轮结束后等待配置的间隔再执行，单轮异常记录日志后交给下一轮继续处理。 */
    @Scheduled(
            initialDelayString = "${web-forge.vue-task.timeout-sweep.fixed-delay-ms:5000}",
            fixedDelayString = "${web-forge.vue-task.timeout-sweep.fixed-delay-ms:5000}")
    public void expireTimedOutTasks() {
        try {
            int expired = taskService.expireTasks(batchSize);
            if (expired > 0) {
                log.info("已处理 {} 个超时 Vue 任务", expired);
            }
        } catch (RuntimeException exception) {
            log.error("Vue 超时任务收尾失败，将在下一轮继续处理", exception);
        }
    }
}
