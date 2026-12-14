package com.gyk.webforge.config;

import com.gyk.webforge.controller.VueTaskController;
import com.gyk.webforge.mq.VueBuildTaskConsumer;
import com.gyk.webforge.mq.VueGenerationTaskConsumer;
import com.gyk.webforge.mq.VueTaskMessagePublisher;
import com.gyk.webforge.schedule.VueTaskDispatchScheduler;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class VueTaskMqConfigTest {

    /** 功能关闭时无需登录、Mapper 或 MQ 连接，相关接口和后台补发均不注册。 */
    @Test
    void disabledConfigurationDoesNotCreateClientsOrEndpoints() {
        new ApplicationContextRunner().withUserConfiguration(VueTaskMqConfig.class, VueTaskController.class,
                        VueTaskMessagePublisher.class, VueTaskDispatchScheduler.class)
                .withPropertyValues("web-forge.vue-task.mq.enabled=false")
                .run(context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(0, context.getBeansOfType(VueTaskController.class).size());
                    assertEquals(0, context.getBeansOfType(org.apache.rocketmq.client.producer.DefaultMQProducer.class).size());
                });
    }

    /** 开启 MQ 却未启用超时收尾时，在创建客户端之前拒绝启动。 */
    @Test
    void enabledMqRequiresTimeoutSweep() {
        new ApplicationContextRunner().withUserConfiguration(VueTaskMqConfig.class)
                .withPropertyValues("web-forge.vue-task.mq.enabled=true")
                .run(context -> {
                    assertNotNull(context.getStartupFailure());
                    Throwable root = context.getStartupFailure();
                    while (root.getCause() != null) {
                        root = root.getCause();
                    }
                    assertTrue(root.getMessage().contains("timeout-sweep.enabled"));
                });
    }

    /** 原生消费者保留有界并发，消费等待时间覆盖任务执行预算，使用不同组。 */
    @Test
    void nativeClientsUseSeparateConcurrencyAndLongEnoughTimeout() throws Exception {
        VueTaskMqProperties properties = new VueTaskMqProperties();
        VueTaskMqConfig config = new VueTaskMqConfig(properties, true);
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var generation = config.vueTaskGenerationMqConsumer(mock(VueGenerationTaskConsumer.class), 300, meters);
        var build = config.vueTaskBuildMqConsumer(mock(VueBuildTaskConsumer.class), 480, meters);
        var producer = config.vueTaskMqProducer();
        try {
            assertEquals(8, generation.getConsumeThreadMax());
            assertEquals(8, generation.getConsumeThreadMin());
            assertEquals(4, build.getConsumeThreadMax());
            assertEquals(4, build.getConsumeThreadMin());
            assertTrue(generation.getConsumeTimeout() * 60 >= 360);
            assertTrue(build.getConsumeTimeout() * 60 >= 540);
            assertNotEquals(generation.getConsumerGroup(), build.getConsumerGroup());
            assertEquals(0, producer.getRetryTimesWhenSendFailed());
        } finally {
            generation.shutdown();
            build.shutdown();
            producer.shutdown();
        }
    }

    @Test
    void shippedConfigurationBindsSingleNodeDefaults() throws IOException {
        assertSingleNodeSettings(Map.of(), 8, 4, 32, 10);
    }

    @Test
    void shippedConfigurationAllowsSingleNodeOverrides() throws IOException {
        assertSingleNodeSettings(Map.of(
                "WEBFORGE_VUE_GENERATION_CONCURRENCY", "4",
                "WEBFORGE_VUE_BUILD_CONCURRENCY", "2",
                "WEBFORGE_DB_POOL_MAX_SIZE", "16",
                "WEBFORGE_DB_POOL_MIN_IDLE", "4"
        ), 4, 2, 16, 4);
    }

    private static void assertSingleNodeSettings(Map<String, Object> overrides, int generationConcurrency,
                                                 int buildConcurrency, int maximumPoolSize, int minimumIdle) throws IOException {
        var sources = new MutablePropertySources();
        sources.addFirst(new MapPropertySource("overrides", overrides));
        var yaml = new ClassPathResource("application.yml");
        new YamlPropertySourceLoader().load("application", yaml).forEach(sources::addLast);
        var binder = new Binder(ConfigurationPropertySources.from(sources),
                new PropertySourcesPlaceholdersResolver(sources));
        var mq = binder.bind("web-forge.vue-task.mq", VueTaskMqProperties.class).get();
        assertEquals(generationConcurrency, mq.getGenerationConcurrency());
        assertEquals(buildConcurrency, mq.getBuildConcurrency());
        assertEquals(maximumPoolSize, binder.bind("spring.datasource.hikari.maximum-pool-size", Integer.class).get());
        assertEquals(minimumIdle, binder.bind("spring.datasource.hikari.minimum-idle", Integer.class).get());
    }

    @Test
    void shippedConfigurationLoadsAndProvidesTimeForOneSend() throws Exception {
        var yaml = new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml")).getFirst();
        var properties = new VueTaskMqProperties();
        String prefix = "web-forge.vue-task.mq.";
        properties.setSendTimeoutMs((Integer) yaml.getProperty(prefix + "send-timeout-ms"));
        properties.setRedispatchIntervalSeconds((Integer) yaml.getProperty(prefix + "redispatch-interval-seconds"));
        properties.validate();
        properties.setSendTimeoutMs(properties.getRedispatchIntervalSeconds() * 1000);
        assertThrows(IllegalStateException.class, properties::validate);
    }

    /** 阶段主题或消费者组混用会造成错投，配置检查明确拒绝。 */
    @Test
    void invalidTopicOrGroupCombinationIsRejected() {
        VueTaskMqProperties properties = new VueTaskMqProperties();
        properties.setBuildTopic(properties.getGenerationTopic());
        assertThrows(IllegalStateException.class, properties::validate);
        properties.setBuildTopic("BuildTopic");
        properties.setBuildGroup(properties.getGenerationGroup());
        assertThrows(IllegalStateException.class, properties::validate);
    }
}
