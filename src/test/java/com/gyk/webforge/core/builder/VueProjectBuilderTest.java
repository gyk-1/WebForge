package com.gyk.webforge.core.builder;

import com.gyk.webforge.model.enums.AppBuildStatusEnum;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 构建状态与失败原因的离线单测：只走不依赖 npm 的分支，不真的起子进程
 */
class VueProjectBuilderTest {

    private VueProjectBuilder builder;

    private Path tempDir;

    @BeforeEach
    void setUp() throws IOException {
        builder = new VueProjectBuilder();
        tempDir = Files.createTempDirectory("web-forge-builder-test");
    }

    @AfterEach
    void tearDown() throws IOException {
        if (Files.exists(tempDir)) {
            try (var stream = Files.walk(tempDir)) {
                for (Path path : stream.sorted((a, b) -> b.getNameCount() - a.getNameCount()).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    @Test
    void unknownProjectReportedAsNeverBuilt() {
        VueProjectBuilder.BuildState state = builder.getBuildState(tempDir.resolve("not-exists").toString());
        Assertions.assertEquals(AppBuildStatusEnum.NONE, state.status());
        Assertions.assertEquals(0L, state.updatedAt());
    }

    @Test
    void missingDirectoryIsAFailureWithReason() {
        String projectPath = tempDir.resolve("not-exists").toString();
        VueProjectBuilder.BuildResult result = builder.buildProject(projectPath);
        Assertions.assertFalse(result.success());
        // 失败原因必须能被前端读出来，而不是只留在日志里（复盘 02 §3.3）
        Assertions.assertTrue(result.message().contains("项目目录不存在"), result.message());
    }

    @Test
    void missingPackageJsonIsAFailureWithReason() throws IOException {
        VueProjectBuilder.BuildResult result = builder.buildProject(tempDir.toString());
        Assertions.assertFalse(result.success());
        Assertions.assertTrue(result.message().contains("package.json"), result.message());
    }

    @Test
    void asyncBuildPublishesTerminalStateWithoutThrowing() throws InterruptedException {
        String projectPath = tempDir.toString();
        builder.buildProjectAsync(projectPath);
        VueProjectBuilder.BuildState state = waitUntilNotRunning(projectPath);
        Assertions.assertEquals(AppBuildStatusEnum.FAILED, state.status());
        Assertions.assertTrue(state.message().contains("package.json"), state.message());
        Assertions.assertTrue(state.updatedAt() > 0L);
    }

    /**
     * 等异步线程把 RUNNING 写成终态
     */
    private VueProjectBuilder.BuildState waitUntilNotRunning(String projectPath) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            VueProjectBuilder.BuildState state = builder.getBuildState(projectPath);
            if (state.status() != AppBuildStatusEnum.RUNNING && state.status() != AppBuildStatusEnum.NONE) {
                return state;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("构建状态一直停在 RUNNING");
    }
}
