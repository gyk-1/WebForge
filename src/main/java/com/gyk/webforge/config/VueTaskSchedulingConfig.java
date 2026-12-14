package com.gyk.webforge.config;

import com.gyk.webforge.schedule.VueTaskTimeoutScheduler;
import com.gyk.webforge.service.VueGenerationTaskService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 开关开启后注册 Vue 超时收尾任务及 Spring 定时调度。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "web-forge.vue-task.timeout-sweep", name = "enabled", havingValue = "true")
@EnableScheduling
public class VueTaskSchedulingConfig {

    /** 将任务服务和每轮处理上限交给调度器，执行间隔由定时注解读取。 */
    @Bean
    public VueTaskTimeoutScheduler vueTaskTimeoutScheduler(
            VueGenerationTaskService taskService,
            @Value("${web-forge.vue-task.timeout-sweep.batch-size:100}") int batchSize) {
        return new VueTaskTimeoutScheduler(taskService, batchSize);
    }
}
