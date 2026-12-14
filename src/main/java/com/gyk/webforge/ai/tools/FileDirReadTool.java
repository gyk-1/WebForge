package com.gyk.webforge.ai.tools;

import com.gyk.webforge.ai.VueTaskExecutionManager;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * 文件目录读取工具
 * 读取当前会话的项目文件，不跟随目录和文件链接。
 */
@Slf4j
public class FileDirReadTool {

    private final VueTaskExecutionManager executionManager;

    /** 注入共享管理器，让目录扫描使用本次调用绑定的项目根目录。 */
    public FileDirReadTool(VueTaskExecutionManager executionManager) {
        this.executionManager = executionManager;
    }

    /**
     * 需要忽略的文件和目录
     */
    private static final Set<String> IGNORED_NAMES = Set.of(
            "node_modules", ".git", "dist", "build", ".DS_Store",
            ".env", "target", ".mvn", ".idea", ".vscode", "coverage"
    );

    /**
     * 需要忽略的文件扩展名
     */
    private static final Set<String> IGNORED_EXTENSIONS = Set.of(
            ".log", ".tmp", ".cache", ".lock"
    );

    /** 扫描当前任务的普通文件，排除依赖、产物及隐藏配置。 */
    @Tool("列出指定目录中已经存在的文件，每行是可直接传给文件工具的项目相对路径")
    public String readDir(
            @P("目录的相对路径，为空则读取整个项目结构")
            String relativeDirPath,
            @ToolMemoryId Object memoryId
    ) {
        try {
            return executionManager.withProjectFiles(memoryId, projectFiles -> {
                Path path = projectFiles.resolveWithinProject(relativeDirPath);
                if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    return "错误：目录不存在或不是目录 - " + logSafe(relativeDirPath);
                }
                StringBuilder structure = new StringBuilder();
                structure.append("已存在的文件（项目相对路径）：\n");
                Path root = projectFiles.getProjectRoot();
                List<Path> files = new ArrayList<>();
                Files.walkFileTree(path, new SimpleFileVisitor<Path>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path directory, BasicFileAttributes attributes) {
                        return shouldIgnorePath(root.relativize(directory))
                                ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attributes) throws IOException {
                        Path relative = root.relativize(file);
                        if (attributes.isRegularFile() && !shouldIgnorePath(relative)) {
                            files.add(relative);
                        }
                        return FileVisitResult.CONTINUE;
                    }
                });
                files.stream()
                        .sorted(Comparator.comparingInt(Path::getNameCount).thenComparing(Path::toString))
                        .forEach(file -> structure.append(file.toString().replace('\\', '/')).append('\n'));
                return structure.toString();
            });

        } catch (IllegalArgumentException e) {
            String errorMessage = "目录读取被拒绝: " + logSafe(relativeDirPath) + "，原因: " + e.getMessage();
            log.warn(errorMessage);
            return errorMessage;
        } catch (Exception e) {
            String errorMessage = "读取目录结构失败: " + logSafe(relativeDirPath) + ", 错误: " + e.getMessage();
            log.error(errorMessage, e);
            return errorMessage;
        }
    }

    /** 忽略规则始终相对项目根，不能因缩小查询目录而丢失被忽略的祖先目录。 */
    private boolean shouldIgnorePath(Path relative) {
        for (Path part : relative) {
            if (shouldIgnore(part.toString())) {
                return true;
            }
        }
        return false;
    }

    /**
     * 判断是否应该忽略该文件或目录
     */
    private boolean shouldIgnore(String fileName) {
        // 检查是否在忽略名称列表中
        if (IGNORED_NAMES.contains(fileName)) {
            return true;
        }

        // 检查文件扩展名
        return IGNORED_EXTENSIONS.stream().anyMatch(fileName::endsWith);
    }

    /**
     * 路径由模型生成，去掉换行避免日志伪造（注入伪造日志行）
     */
    private String logSafe(String path) {
        return path == null ? "（根目录）" : path.replaceAll("[\\r\\n]", "_");
    }
}
