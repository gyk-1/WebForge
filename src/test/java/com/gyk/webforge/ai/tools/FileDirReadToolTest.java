package com.gyk.webforge.ai.tools;

import cn.hutool.json.JSONUtil;
import com.gyk.webforge.ai.VueTaskExecutionManager;
import com.gyk.webforge.core.handler.JsonMessageStreamHandler;
import com.gyk.webforge.model.dto.vuetask.VueTaskStreamResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Flux;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实目录、读取和流处理契约；会话管理器只负责将测试调用定位到独占目录。 */
class FileDirReadToolTest {

    @TempDir
    Path project;

    private FileDirReadTool directory;
    private FileReadTool reader;

    @BeforeEach
    void setUp() throws Exception {
        var files = new VueProjectFiles(project);
        var manager = mock(VueTaskExecutionManager.class);
        when(manager.withProjectFiles(any(), any())).thenAnswer(invocation ->
                invocation.<VueTaskExecutionManager.FileOperation>getArgument(1).execute(files));
        directory = new FileDirReadTool(manager);
        reader = new FileReadTool(manager);
    }

    @Test
    void rootListingUsesStableProjectRelativePathsAndPreservesDuplicateLeafNames() throws Exception {
        fixture("src/pages/Home.vue", "page-home");
        fixture("src/components/Home.vue", "component-home");
        fixture("src/pages/中文.vue", "中文页面");
        fixture("package.json", "{}");

        List<String> paths = paths(directory.readDir("", 42L));

        assertEquals(List.of("package.json", "src/components/Home.vue", "src/pages/Home.vue", "src/pages/中文.vue"), paths);
        assertEquals(paths, paths(directory.readDir(null, 42L)));
        assertTrue(reader.readFile("src/pages/Home.vue", null, null, 42L).contains("page-home"));
        assertTrue(reader.readFile("src/components/Home.vue", null, null, 42L).contains("component-home"));
        assertFalse(String.join("\n", paths).contains(project.toAbsolutePath().toString()));
    }

    @Test
    void subdirectoryAndWindowsStyleQueriesReturnPathsReadableFromTheProjectRoot() throws Exception {
        fixture("src/pages/Home.vue", "home");
        fixture("src/pages/admin/Dashboard.vue", "dashboard");
        fixture("src/components/Outside.vue", "outside-query");

        for (String query : List.of("src/pages", "src\\pages")) {
            List<String> paths = paths(directory.readDir(query, 42L));
            assertEquals(List.of("src/pages/Home.vue", "src/pages/admin/Dashboard.vue"), paths);
            for (String path : paths) {
                assertFalse(path.contains("\\"));
                String content = reader.readFile(path, null, null, 42L);
                assertTrue(content.startsWith("已读取 "), () -> "列出的路径必须可直接读取：" + content);
            }
        }
    }

    @Test
    void ignoredDirectoriesAndExtensionsAreExcludedFromRootListing() throws Exception {
        fixture("src/App.vue", "visible");
        for (String ignored : List.of("node_modules/lib/index.js", "dist/index.html", ".git/config",
                "coverage/report.html", "debug.log", "scratch.tmp", ".env")) {
            fixture(ignored, "test-placeholder");
        }
        assertEquals(List.of("src/App.vue"), paths(directory.readDir("", 42L)));
    }

    @Test
    void directlyQueryingAnIgnoredDirectoryDoesNotExposeItsFiles() throws Exception {
        fixture("node_modules/lib/index.js", "dependency");
        fixture("dist/index.html", "artifact");

        for (String query : List.of("node_modules", "node_modules/lib", "dist")) {
            assertTrue(paths(directory.readDir(query, 42L)).isEmpty(),
                    () -> "直接查询也应遵守忽略规则：" + query);
        }
    }

    @Test
    void actualSuccessfulListingIsSilentAndNotMisclassifiedAsAFailedTool() throws Exception {
        fixture("src/App.vue", "visible");
        String result = directory.readDir("src", 42L);
        List<VueTaskStreamResult> summaries = new ArrayList<>();

        List<String> display = new JsonMessageStreamHandler()
                .handleEvents(Flux.just(event(result)), summaries::add).collectList().block();

        assertNotNull(display);
        assertTrue(display.isEmpty(), "真实目录成功结果不应产生工具失败提示");
        assertEquals(1, summaries.size());
        assertEquals("", summaries.getFirst().aiResponse());
        assertFalse(summaries.getFirst().successfulMutationSeen());
    }

    @Test
    void actualDirectoryErrorIsVisibleAndDoesNotClaimMutation() {
        String result = directory.readDir("../outside", 42L);
        List<VueTaskStreamResult> summaries = new ArrayList<>();
        List<String> display = new JsonMessageStreamHandler()
                .handleEvents(Flux.just(event(result)), summaries::add).collectList().block();

        assertNotNull(display);
        assertTrue(String.join("", display).contains("[工具未成功]"));
        assertTrue(String.join("", display).contains("目录读取被拒绝"));
        assertFalse(summaries.getFirst().successfulMutationSeen());
    }

    @Test
    void absolutePathsAndMissingDirectoriesAreRejected() {
        assertTrue(directory.readDir(project.toAbsolutePath().toString(), 42L).startsWith("目录读取被拒绝:"));
        assertTrue(directory.readDir("missing", 42L).startsWith("错误：目录不存在或不是目录"));
    }

    private void fixture(String relative, String content) throws Exception {
        Path file = project.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static List<String> paths(String result) {
        assertNotNull(result);
        assertTrue(result.startsWith("已存在的文件（项目相对路径）："), () -> "目录应成功：" + result);
        return result.lines().skip(1).filter(line -> !line.isBlank()).toList();
    }

    private static String event(String result) {
        return JSONUtil.toJsonStr(Map.of("type", "tool_executed", "id", "directory-1", "name", "readDir",
                "arguments", "{\"relativeDirPath\":\"src\"}", "result", result));
    }
}
