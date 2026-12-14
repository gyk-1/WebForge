package com.gyk.webforge.core.builder;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** 显式开启后使用本机 node、npm 验证真实进程、输出排空和超时清理，无需下载依赖。 */
@EnabledIfEnvironmentVariable(named = "VUE_BUILD_PROCESS_TESTS", matches = "true")
@org.junit.jupiter.api.Tag("external-service")
class VueProjectBuilderProcessTest {

    @TempDir
    Path root;
    private final VueProjectBuilder builder = new VueProjectBuilder();

    /** 实际 npm install 和 npm run build 在带空格目录中执行，并产生独立静态输出。 */
    @Test
    void realNpmBuildRunsInDirectoryWithSpaces() throws Exception {
        Path project = fixture("""
                const fs = require('node:fs');
                fs.mkdirSync('dist/assets', {recursive:true});
                fs.writeFileSync('dist/index.html', '<html>real npm</html>');
                fs.writeFileSync('dist/assets/main.js', 'console.log("ready")');
                """, false);
        var result = builder.buildProject(project.toString(), LocalDateTime.now(ZoneOffset.UTC).plusSeconds(30));
        assertTrue(result.success(), result.message());
        assertTrue(Files.isRegularFile(project.resolve("dist/index.html")));
    }

    /** 已过截止时间时不启动构建脚本，不留下进程副作用。 */
    @Test
    void expiredDeadlineDoesNotStartCommand() throws Exception {
        Path project = fixture("require('node:fs').writeFileSync('started', 'yes');", true);
        var result = builder.buildProject(project.toString(), LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        assertFalse(result.success());
        assertTrue(result.message().contains("超时"));
        assertFalse(Files.exists(project.resolve("started")));
    }

    /** 截止时间结束后，npm 及脚本生成的子进程都结束，构建不会等待默认三分钟。 */
    @Test
    void timeoutTerminatesSpawnedChildProcess() throws Exception {
        Path project = fixture(hangingScript(), true);
        long start = System.nanoTime();
        try {
            var result = builder.buildProject(project.toString(), LocalDateTime.now(ZoneOffset.UTC).plusSeconds(3));
            assertFalse(result.success());
            assertTrue(result.message().contains("超时"));
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 8);
            assertTrue(Files.exists(project.resolve("child.pid")), "需要确认脚本确实产生了子进程");
            assertChildStopped(project);
        } finally {
            stopTestChild(project);
        }
    }

    /** 消费线程被中断时终止子进程，并保留线程中断标记。 */
    @Test
    void interruptionTerminatesChildAndPreservesInterruptFlag() throws Exception {
        Path project = fixture(hangingScript(), true);
        AtomicReference<VueProjectBuilder.BuildResult> result = new AtomicReference<>();
        AtomicBoolean interrupted = new AtomicBoolean();
        Thread worker = Thread.ofPlatform().start(() -> {
            result.set(builder.buildProject(project.toString(), LocalDateTime.now(ZoneOffset.UTC).plusSeconds(30)));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            while (!Files.exists(project.resolve("child.pid")) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertTrue(Files.exists(project.resolve("child.pid")));
            worker.interrupt();
            worker.join(5000);
            assertFalse(worker.isAlive());
            assertFalse(result.get().success());
            assertTrue(result.get().message().contains("中断"));
            assertTrue(interrupted.get());
            assertChildStopped(project);
        } finally {
            worker.interrupt();
            worker.join(5000);
            stopTestChild(project);
        }
    }

    /** 大量标准输出不会堵塞 npm，失败信息只保留末尾并清理 ANSI 颜色码。 */
    @Test
    void largeOutputIsDrainedAndFailureTailIsRetained() throws Exception {
        Path project = fixture("""
                for (let i=0;i<5000;i++) console.log('output-' + i);
                console.error('\u001b[31mFINAL-BUILD-ERROR\u001b[0m');
                process.exitCode = 3;
                """, true);
        var result = builder.buildProject(project.toString(), LocalDateTime.now(ZoneOffset.UTC).plusSeconds(15));
        assertFalse(result.success());
        assertTrue(result.message().contains("FINAL-BUILD-ERROR"));
        assertFalse(result.message().contains("output-0\n"));
        assertFalse(result.message().contains("\u001b["));
    }

    /** 创建不依赖网络的 npm 工程，空依赖目录仅用于跳过安装以精确验证构建进程。 */
    private Path fixture(String script, boolean skipInstall) throws Exception {
        Path project = Files.createDirectories(root.resolve("project with spaces"));
        Files.writeString(project.resolve("package.json"), """
                {"name":"vue-build-process-test","version":"1.0.0","scripts":{"build":"node build.cjs"}}
                """);
        Files.writeString(project.resolve("build.cjs"), script);
        if (skipInstall) {
            Files.createDirectory(project.resolve("node_modules"));
        }
        return project;
    }

    /** 用当前 node 可执行文件产生长驻子进程，PID 仅写入本例的临时目录。 */
    private String hangingScript() {
        return """
                const {spawn} = require('node:child_process');
                const fs = require('node:fs');
                const child = spawn(process.execPath, ['-e', 'setInterval(()=>{},1000)'], {stdio:'inherit'});
                fs.writeFileSync('child.pid', String(child.pid));
                setInterval(()=>{},1000);
                """;
    }

    /** 在短时间内确认本例创建的子进程已经停止。 */
    private void assertChildStopped(Path project) throws Exception {
        long pid = Long.parseLong(Files.readString(project.resolve("child.pid")));
        long deadline = System.nanoTime() + Duration.ofSeconds(2).toNanos();
        while (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false) && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "子进程仍在运行");
    }

    /** 断言失败时也仅清理由本例 PID 文件记录的进程，避免留下测试子进程。 */
    private void stopTestChild(Path project) throws Exception {
        if (Files.exists(project.resolve("child.pid"))) {
            long pid = Long.parseLong(Files.readString(project.resolve("child.pid")));
            ProcessHandle.of(pid).filter(ProcessHandle::isAlive).ifPresent(ProcessHandle::destroyForcibly);
        }
    }
}
