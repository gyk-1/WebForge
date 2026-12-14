package com.gyk.webforge.schedule;

import com.gyk.webforge.config.VueTaskSchedulingConfig;
import com.gyk.webforge.service.VueGenerationTaskService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class VueTaskTimeoutSchedulerTest {

    /** 缺少开关或显式关闭时，应用上下文均不注册超时调度器。 */
    @Test
    void disabledOrMissingSwitchDoesNotRegisterScheduler() {
        VueGenerationTaskService service = mock(VueGenerationTaskService.class);
        ApplicationContextRunner runner = runner(service);
        runner.run(context -> {
            assertThat(context).doesNotHaveBean(VueTaskTimeoutScheduler.class);
            assertThat(context).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
        });
        runner.withPropertyValues("web-forge.vue-task.timeout-sweep.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(VueTaskTimeoutScheduler.class);
            assertThat(context).doesNotHaveBean(ScheduledAnnotationBeanPostProcessor.class);
        });
        verifyNoInteractions(service);
    }

    /** 开启后注册一个周期任务，并将配置的批次大小传给任务服务。 */
    @Test
    void enabledSwitchRegistersScheduledTaskAndConfiguredBatchSize() {
        VueGenerationTaskService service = mock(VueGenerationTaskService.class);
        runner(service).withPropertyValues(
                "web-forge.vue-task.timeout-sweep.enabled=true",
                "web-forge.vue-task.timeout-sweep.fixed-delay-ms=3600000",
                "web-forge.vue-task.timeout-sweep.batch-size=3")
                .run(context -> {
                    assertThat(context).hasSingleBean(VueTaskTimeoutScheduler.class);
                    ScheduledAnnotationBeanPostProcessor processor =
                            context.getBean(ScheduledAnnotationBeanPostProcessor.class);
                    assertThat(processor.getScheduledTasks()).hasSize(1);
                    context.getBean(VueTaskTimeoutScheduler.class).expireTimedOutTasks();
                    verify(service).expireTasks(3);
                });
    }

    /** 某轮数据库调用抛出异常后，下一次调用仍然能够继续执行。 */
    @Test
    void failedRoundDoesNotPreventFollowingRound() {
        VueGenerationTaskService service = mock(VueGenerationTaskService.class);
        when(service.expireTasks(100)).thenThrow(new IllegalStateException("模拟数据库连接失败")).thenReturn(2);
        VueTaskTimeoutScheduler scheduler = new VueTaskTimeoutScheduler(service, 100);

        assertDoesNotThrow(scheduler::expireTimedOutTasks);
        assertDoesNotThrow(scheduler::expireTimedOutTasks);
        verify(service, times(2)).expireTasks(100);
    }

    /** 用最小 Spring 上下文验证条件配置，避免启动数据库和模型客户端。 */
    private static ApplicationContextRunner runner(VueGenerationTaskService service) {
        return new ApplicationContextRunner()
                .withUserConfiguration(VueTaskSchedulingConfig.class)
                .withBean(VueGenerationTaskService.class, () -> service);
    }
}
