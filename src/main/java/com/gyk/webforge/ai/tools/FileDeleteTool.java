package com.gyk.webforge.ai.tools;

import com.gyk.webforge.ai.VueTaskExecutionManager;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 文件删除工具
 * 支持 AI 通过工具调用的方式删除项目内文件
 */
@Slf4j
public class FileDeleteTool {

    private final VueTaskExecutionManager executionManager;

    /** 注入共享管理器，删除操作受当前任务的生命周期约束。 */
    public FileDeleteTool(VueTaskExecutionManager executionManager) {
        this.executionManager = executionManager;
    }

    /** 在当前任务目录删除普通文件，继续保护项目必需文件。 */
    @Tool("删除项目内的指定文件，禁止删除重要文件（package.json、vite.config.js、index.html、main.js、App.vue 等）")
    public String deleteFile(
            @P("文件的相对路径，例如 src/components/Header.vue")
            String relativeFilePath,
            @ToolMemoryId Object memoryId
    ) {
        try {
            return executionManager.withProjectFiles(memoryId, projectFiles -> {
                Path path = projectFiles.resolveWithinProject(relativeFilePath);
                if (path.equals(projectFiles.getProjectRoot())) {
                    return "错误：不能删除项目根目录";
                }
                if (!Files.exists(path)) {
                    return "警告：文件不存在，无需删除 - " + logSafe(relativeFilePath);
                }
                if (!Files.isRegularFile(path)) {
                    return "错误：指定路径不是文件，无法删除 - " + logSafe(relativeFilePath);
                }
                String fileName = path.getFileName().toString();
                if (isImportantFile(fileName)) {
                    return "错误：不允许删除重要文件 - " + fileName;
                }
                Files.delete(path);
                log.info("成功删除文件: {}", path.toAbsolutePath());
                return "文件删除成功: " + logSafe(relativeFilePath);
            });
        } catch (IllegalArgumentException e) {
            String errorMessage = "删除被拒绝: " + logSafe(relativeFilePath) + "，原因: " + e.getMessage();
            log.warn(errorMessage);
            return errorMessage;
        } catch (Exception e) {
            String errorMessage = "删除文件失败: " + logSafe(relativeFilePath) + ", 错误: " + e.getMessage();
            log.error(errorMessage, e);
            return errorMessage;
        }
    }

    /**
     * 判断是否是重要文件，不允许删除
     */
    private boolean isImportantFile(String fileName) {
        String[] importantFiles = {
                "package.json", "package-lock.json", "yarn.lock", "pnpm-lock.yaml",
                "vite.config.js", "vite.config.ts", "vue.config.js",
                "tsconfig.json", "tsconfig.app.json", "tsconfig.node.json",
                "index.html", "main.js", "main.ts", "App.vue", ".gitignore", "README.md"
        };
        for (String important : importantFiles) {
            if (important.equalsIgnoreCase(fileName)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 路径由模型生成，去掉换行避免日志伪造（注入伪造日志行）
     */
    private String logSafe(String path) {
        return path == null ? "null" : path.replaceAll("[\\r\\n]", "_");
    }
}
