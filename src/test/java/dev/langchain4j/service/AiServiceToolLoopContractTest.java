package dev.langchain4j.service;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 用户确认的工具循环行为契约；使用真实保护器，不调用真实模型。 */
class AiServiceToolLoopContractTest {

    @Test
    void equivalentJsonFormattingStillCountsAsRepeatedReading() {
        // Given: 四种参数文本表示完全相同的文件读取。
        var guard = new AiServiceStreamingResponseHandler.ToolLoopGuard();
        List<String> arguments = List.of(
                "{\"relativeFilePath\":\"src/App.vue\"}",
                "{ \"relativeFilePath\":\"src/App.vue\"}",
                "{\"relativeFilePath\" : \"src/App.vue\"}",
                "{\n  \"relativeFilePath\": \"src/App.vue\"\n}");

        // When / Then: 首次读取和前两次重复放行，第三次重复必须拦截。
        for (int round = 0; round < 3; round++) {
            assertNull(guard.check(read("call-" + round, arguments.get(round))),
                    "首次读取和前两次重复应当放行");
        }
        assertNotNull(guard.check(read("call-3", arguments.get(3))),
                "JSON 空白变化不能绕过连续重复读取限制");
    }

    @Test
    void readingDifferentFilesDoesNotTriggerRepeatedReadLimit() {
        // Given: 正常生成过程中依次读取不同文件。
        var guard = new AiServiceStreamingResponseHandler.ToolLoopGuard();
        List<String> paths = List.of("src/App.vue", "src/main.js", "src/pages/Home.vue", "src/pages/About.vue");

        // When / Then: 与重复场景形成对照，避免实现把所有读取都拦截。
        for (int index = 0; index < paths.size(); index++) {
            String arguments = "{\"relativeFilePath\":\"" + paths.get(index) + "\"}";
            assertNull(guard.check(read("call-" + index, arguments)),
                    "读取新文件不应被当作无效重复读取");
        }
    }

    private static List<ToolExecutionRequest> read(String id, String arguments) {
        return List.of(ToolExecutionRequest.builder()
                .id(id).name("readFile").arguments(arguments).build());
    }
}
