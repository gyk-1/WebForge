package com.gyk.webforge.ai.tools;

import com.gyk.webforge.ai.VueTaskExecutionManager;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;

/**
 * 文件读取工具
 * 记忆窗口里旧文件的正文会被压缩成占位符，这个工具是模型取回正文的唯一通道
 */
@Slf4j
public class FileReadTool {

    private final VueTaskExecutionManager executionManager;

    /** 注入共享执行管理器，在每次工具调用时解析当前任务的目录。 */
    public FileReadTool(VueTaskExecutionManager executionManager) {
        this.executionManager = executionManager;
    }

    /** 在当前有效会话内读取文件，保留原有分行读取能力。 */
    @Tool("读取项目内已存在的文件内容。要修改一个已存在的文件，必须先读取它；文件较大时用 offset/limit 只读需要的那几行")
    public String readFile(
            @P("文件的相对路径，例如 src/App.vue")
            String relativeFilePath,
            @P(value = "起始行号，从 1 开始；不填表示从头开始", required = false)
            Integer offset,
            @P(value = "读取的行数；不填表示读到文件末尾", required = false)
            Integer limit,
            @ToolMemoryId Object memoryId
    ) {
        try {
            return executionManager.withProjectFiles(memoryId, projectFiles -> {
                String content = projectFiles.read(relativeFilePath, offset, limit);
                return "已读取 " + relativeFilePath + ":\n" + content;
            });
        } catch (IllegalArgumentException e) {
            String errorMessage = "读取被拒绝: " + logSafe(relativeFilePath) + "，原因: " + e.getMessage();
            log.warn(errorMessage);
            return errorMessage;
        } catch (Exception e) {
            String errorMessage = "文件读取失败: " + logSafe(relativeFilePath) + ", 错误: " + e.getMessage();
            log.error(errorMessage, e);
            return errorMessage;
        }
    }

    /**
     * 路径由模型生成，去掉换行避免日志伪造（注入伪造日志行）
     */
    private String logSafe(String path) {
        return path == null ? "null" : path.replaceAll("[\\r\\n]", "_");
    }
}
