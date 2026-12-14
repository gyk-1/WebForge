package dev.langchain4j.service;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class AiServiceToolLoopGuardTest {

    @Test
    void stopsRepeatingReadsEvenWhenCallIdsAndOrderChange() {
        var guard = new AiServiceStreamingResponseHandler.ToolLoopGuard();
        for (int round = 1; round <= 4; round++) {
            var home = tool("home-" + round, "readFile", "{\"relativeFilePath\":\"src/pages/HomePage.vue\"}");
            var directory = tool("dir-" + round, "readDir", "{\"relativeDirPath\":\"src/pages\"}");
            var requests = round % 2 == 0 ? List.of(directory, home) : List.of(home, directory);
            if (round < 4) {
                assertNull(guard.check(requests));
            } else {
                assertNotNull(guard.check(requests));
            }
        }
    }

    @Test
    void allowsReadingTheSamePathAfterAWriteAndCapsLongToolChains() {
        var guard = new AiServiceStreamingResponseHandler.ToolLoopGuard();
        var read = List.of(tool("read", "readFile", "{\"relativeFilePath\":\"src/App.vue\"}"));
        var write = List.of(tool("write", "writeFile", "{}"));
        for (int round = 0; round < 20; round++) {
            assertNull(guard.check(read));
            assertNull(guard.check(write));
            // 重置现在依赖真实执行后的成功结果；仅有 writeFile 请求不再算推进。
            guard.onToolExecuted(write.getFirst(), "文件写入成功: src/App.vue");
        }
        assertNotNull(guard.check(read));
    }

    private ToolExecutionRequest tool(String id, String name, String arguments) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments(arguments).build();
    }
}
