package com.gyk.webforge.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Vue 任务投递和消费配置，不承载具体业务状态。 */
@Data
@ConfigurationProperties("web-forge.vue-task.mq")
public class VueTaskMqProperties {
    private String nameServer = "127.0.0.1:9876";
    private String producerGroup = "web_forge_vue_producer";
    private String generationGroup = "web_forge_vue_generation";
    private String buildGroup = "web_forge_vue_build";
    private String generationTopic = "WebForgeVueGeneration";
    private String buildTopic = "WebForgeVueBuild";
    private int generationConcurrency = 8;
    private int buildConcurrency = 4;
    private int sendTimeoutMs = 1000;
    private int redispatchIntervalSeconds = 15;
    private int maxReconsumeTimes = 3;
    private int dispatchBatchSize = 32;

    /** 开启 MQ 时立即检查配置，防止两个阶段误用同一主题或消费者组。 */
    public void validate() {
        if (nameServer == null || nameServer.isBlank()
                || !validName(producerGroup) || !validName(generationGroup) || !validName(buildGroup)
                || !validName(generationTopic) || !validName(buildTopic)
                || generationGroup.equals(buildGroup) || generationTopic.equals(buildTopic)
                || generationConcurrency < 1 || buildConcurrency < 1 || sendTimeoutMs < 1
                || redispatchIntervalSeconds * 1000L <= sendTimeoutMs
                || maxReconsumeTimes < 1 || dispatchBatchSize < 1 || dispatchBatchSize > 1000) {
            throw new IllegalStateException("Vue MQ 配置无效，请检查主题、消费者组、并发数及超时参数");
        }
    }

    /** 使用明确的普通主题和组名称，避免空值及客户端不支持的字符。 */
    private static boolean validName(String name) {
        return name != null && name.matches("[A-Za-z0-9_-]{1,127}");
    }
}
