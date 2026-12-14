package com.gyk.webforge.core.builder;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.gyk.webforge.model.enums.AppBuildStatusEnum;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 构建 Vue 项目
 */
@Slf4j
@Component
public class VueProjectBuilder {

    /**
     * 最多保留的 npm 输出行数（只留最后的，报错集中在末尾）
     */
    private static final int MAX_KEPT_OUTPUT_LINES = 80;

    /**
     * 等待输出读完的时间
     */
    private static final long OUTPUT_READER_JOIN_MILLIS = 3000;

    /**
     * 前端只关心最近几次构建结果，状态保留到足够覆盖轮询窗口即可
     */
    private static final int MAX_TRACKED_PROJECTS = 500;

    private static final Duration BUILD_STATE_TTL = Duration.ofMinutes(30);

    /**
     * 对外给出的失败原因最大长度，超出保留末尾（真正的报错在末尾）
     */
    private static final int MAX_MESSAGE_CHARS = 4000;

    /**
     * npm / vite 输出里的 ANSI 颜色码，直接回传前端会显示成乱码
     */
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\\u001B\\[[0-9;]*[A-Za-z]");

    /**
     * 构建状态表：项目绝对路径 -> 最近一次构建状态
     */
    private final Cache<String, BuildState> buildStateCache = Caffeine.newBuilder()
            .maximumSize(MAX_TRACKED_PROJECTS)
            .expireAfterWrite(BUILD_STATE_TTL)
            .build();

    /**
     * 一次构建的结果：失败原因必须能带给调用方，不能只留在日志里（复盘 02 §3.3）
     */
    public record BuildResult(boolean success, String message) {

        /** 返回成功结果，供原入口和任务构建入口共用。 */
        static BuildResult ok() {
            return new BuildResult(true, null);
        }

        /** 返回带有可读失败原因的结果。 */
        static BuildResult fail(String message) {
            return new BuildResult(false, message);
        }
    }

    /**
     * 对外可查询的构建状态
     */
    public record BuildState(AppBuildStatusEnum status, String message, long updatedAt) {
    }

    /**
     * 异步构建 Vue 项目，同一项目正在构建时重复触发会被忽略
     *
     * @param projectPath 项目根目录
     */
    public void buildProjectAsync(String projectPath) {
        if (!tryMarkRunning(projectPath)) {
            log.info("项目正在构建中，忽略重复触发：{}", projectPath);
            return;
        }
        Thread.ofVirtual().name("vue-builder-" + System.currentTimeMillis())
                .start(() -> {
                    BuildResult result;
                    try {
                        result = buildProject(projectPath);
                    } catch (Exception e) {
                        log.error("异步构建 Vue 项目时发生异常: {}", e.getMessage(), e);
                        result = BuildResult.fail("构建进程异常：" + e.getMessage());
                    }
                    buildStateCache.put(projectPath, new BuildState(
                            result.success() ? AppBuildStatusEnum.SUCCESS : AppBuildStatusEnum.FAILED,
                            result.message(),
                            System.currentTimeMillis()));
                });
    }

    /**
     * 查询某项目的构建状态，从未构建过返回 NONE
     */
    public BuildState getBuildState(String projectPath) {
        BuildState state = buildStateCache.getIfPresent(projectPath);
        return state == null ? new BuildState(AppBuildStatusEnum.NONE, null, 0L) : state;
    }

    /**
     * 原子地占下"构建中"这个位置，避免同一目录并发跑两份 npm install
     */
    private boolean tryMarkRunning(String projectPath) {
        AtomicBoolean accepted = new AtomicBoolean(false);
        BuildState running = new BuildState(AppBuildStatusEnum.RUNNING, null, System.currentTimeMillis());
        buildStateCache.asMap().compute(projectPath, (key, old) -> {
            if (old != null && old.status() == AppBuildStatusEnum.RUNNING) {
                return old;
            }
            accepted.set(true);
            return running;
        });
        return accepted.get();
    }

    /**
     * 构建 Vue 项目
     *
     * @param projectPath 项目根目录路径
     * @return 构建结果与失败原因
     */
    public BuildResult buildProject(String projectPath) {
        return buildProject(projectPath, null);
    }

    /** 按任务的 UTC 截止时间执行安装和构建，旧入口传空时保留各命令原有超时。 */
    public BuildResult buildProject(String projectPath, LocalDateTime deadlineAt) {
        File projectDir = new File(projectPath);
        if (!projectDir.exists() || !projectDir.isDirectory()) {
            log.error("项目目录不存在：{}", projectPath);
            return BuildResult.fail("项目目录不存在：" + projectPath);
        }
        // 检查是否有 package.json 文件
        File packageJsonFile = new File(projectDir, "package.json");
        if (!packageJsonFile.exists()) {
            log.error("项目目录中没有 package.json 文件：{}", projectPath);
            return BuildResult.fail("项目里没有 package.json，无法构建");
        }
        log.info("开始构建 Vue 项目：{}", projectPath);
        // 执行 npm install
        BuildResult installResult = executeNpmInstall(projectDir, deadlineAt);
        if (!installResult.success()) {
            log.error("npm install 执行失败：{}", projectPath);
            return installResult;
        }
        // 执行 npm run build
        BuildResult buildResult = executeNpmBuild(projectDir, deadlineAt);
        if (!buildResult.success()) {
            log.error("npm run build 执行失败：{}", projectPath);
            return buildResult;
        }
        // 验证 dist 目录是否生成
        File distDir = new File(projectDir, "dist");
        if (!distDir.exists() || !distDir.isDirectory()) {
            log.error("构建完成但 dist 目录未生成：{}", projectPath);
            return BuildResult.fail("命令都执行成功，但没有生成 dist 目录");
        }
        log.info("Vue 项目构建成功，dist 目录：{}", projectPath);
        return BuildResult.ok();
    }

    /**
     * 执行 npm install 命令：依赖已装过就跳过，冷安装才走网络
     */
    private BuildResult executeNpmInstall(File projectDir, LocalDateTime deadlineAt) {
        if (new File(projectDir, "node_modules").exists()) {
            log.info("node_modules 已存在，跳过 npm install：{}", projectDir.getAbsolutePath());
            return BuildResult.ok();
        }
        log.info("执行 npm install...");
        String command = String.format("%s install --no-audit --no-fund", buildCommand("npm"));
        return runCommand(projectDir, command, 300, "npm install", deadlineAt);
    }

    /**
     * 执行 npm run build 命令
     */
    private BuildResult executeNpmBuild(File projectDir, LocalDateTime deadlineAt) {
        log.info("执行 npm run build...");
        String command = String.format("%s run build", buildCommand("npm"));
        return runCommand(projectDir, command, 180, "npm run build", deadlineAt);
    }

    /**
     * 根据操作系统构造命令
     *
     * @param baseCommand
     * @return
     */
    private String buildCommand(String baseCommand) {
        if (isWindows()) {
            return baseCommand + ".cmd";
        }
        return baseCommand;
    }

    /**
     * 操作系统检测
     *
     * @return
     */
    private boolean isWindows() {
        return System.getProperty("os.name").toLowerCase().contains("windows");
    }

    /**
     * 执行命令并把失败原因组装成可读消息
     *
     * @param workingDir     工作目录
     * @param command        命令字符串
     * @param timeoutSeconds 超时时间（秒）
     * @param commandLabel   命令名（用于失败信息）
     * @return 构建结果
     */
    private BuildResult runCommand(File workingDir, String command, int timeoutSeconds, String commandLabel,
                                     LocalDateTime deadlineAt) {
        Process process = null;
        try {
            Instant commandDeadline = Instant.now().plusSeconds(timeoutSeconds);
            if (deadlineAt != null && deadlineAt.toInstant(ZoneOffset.UTC).isBefore(commandDeadline)) {
                commandDeadline = deadlineAt.toInstant(ZoneOffset.UTC);
            }
            if (!commandDeadline.isAfter(Instant.now())) {
                return BuildResult.fail(commandLabel + " 未执行：任务已超时");
            }
            log.info("在目录 {} 中执行命令: {}", workingDir.getAbsolutePath(), command);
            ProcessBuilder processBuilder = isWindows()
                    ? new ProcessBuilder("cmd.exe", "/d", "/c", command)
                    : new ProcessBuilder(command.split("\\s+"));
            processBuilder.directory(workingDir);
            processBuilder.redirectErrorStream(true);
            process = processBuilder.start();
            Process running = process;
            // 等待期间必须把输出读空：管道缓冲区一满 npm 就会阻塞，超时会被误读成命令失败
            Deque<String> outputLines = new ArrayDeque<>();
            Thread reader = Thread.ofVirtual().name("npm-output-reader").start(() -> {
                try (BufferedReader bufferedReader = new BufferedReader(
                        new InputStreamReader(running.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = bufferedReader.readLine()) != null) {
                        synchronized (outputLines) {
                            outputLines.addLast(line);
                            if (outputLines.size() > MAX_KEPT_OUTPUT_LINES) {
                                outputLines.removeFirst();
                            }
                        }
                    }
                } catch (IOException e) {
                    log.warn("读取命令输出中断: {}", e.getMessage());
                }
            });
            // 等待进程完成，设置超时
            long remainingMillis = Math.max(0, Duration.between(Instant.now(), commandDeadline).toMillis());
            boolean finished = process.waitFor(remainingMillis, TimeUnit.MILLISECONDS);
            if (!finished) {
                log.error("命令超过执行或任务截止时间，请求终止进程树");
                terminateProcessTree(process);
                reader.join(OUTPUT_READER_JOIN_MILLIS);
                log.error("超时前输出：\n{}", joined(outputLines));
                return BuildResult.fail(String.format("%s 超时，已请求终止进程树，最后输出：\n%s",
                        commandLabel, describeOutput(workingDir, outputLines)));
            }
            reader.join(OUTPUT_READER_JOIN_MILLIS);
            int exitCode = process.exitValue();
            if (exitCode == 0) {
                if (deadlineAt != null && !deadlineAt.isAfter(LocalDateTime.now(ZoneOffset.UTC))) {
                    return BuildResult.fail(commandLabel + " 结束时任务已超时");
                }
                log.info("命令执行成功: {}", command);
                return BuildResult.ok();
            }
            String output = joined(outputLines);
            log.error("命令执行失败，退出码: {}，目录: {}\n输出（最多保留最后 {} 行）：\n{}",
                    exitCode, workingDir.getAbsolutePath(), MAX_KEPT_OUTPUT_LINES, output);
            return BuildResult.fail(String.format("%s 失败（退出码 %d），最后输出：\n%s",
                    commandLabel, exitCode, describeOutput(workingDir, outputLines)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return BuildResult.fail(commandLabel + " 被中断");
        } catch (Exception e) {
            log.error("执行命令失败: {}, 错误信息: {}", command, e.getMessage());
            return BuildResult.fail(String.format("%s 无法执行：%s", commandLabel, e.getMessage()));
        } finally {
            if (process != null && process.isAlive()) {
                terminateProcessTree(process);
            }
        }
    }

    /** 超时或中断时先记录子进程，再尽力终止整棵进程树，避免只结束 npm 启动器。 */
    private void terminateProcessTree(Process process) {
        List<ProcessHandle> children = new ArrayList<>(process.descendants().toList());
        for (ProcessHandle child : children.reversed()) {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
        process.destroyForcibly();
    }

    /** 在输出收集锁内组装日志，避免读取线程仍在追加时发生并发修改。 */
    private String joined(Deque<String> lines) {
        synchronized (lines) {
            return String.join("\n", lines);
        }
    }

    /**
     * 去掉 ANSI 颜色码和服务器绝对路径，保留开头的诊断以及末尾的输出
     */
    private String describeOutput(File workingDir, Deque<String> lines) {
        String cleaned = ANSI_ESCAPE.matcher(joined(lines)).replaceAll("");
        cleaned = cleaned.replace(workingDir.getAbsolutePath(), workingDir.getName());
        if (cleaned.length() > MAX_MESSAGE_CHARS) {
            String omission = "\n（中间输出已截断）\n";
            int headLength = MAX_MESSAGE_CHARS / 2;
            int tailLength = MAX_MESSAGE_CHARS - headLength - omission.length();
            cleaned = cleaned.substring(0, headLength) + omission
                    + cleaned.substring(cleaned.length() - tailLength);
        }
        return cleaned;
    }

}
