package com.gyk.webforge.ai.tools;

import com.gyk.webforge.ai.VueTaskExecutionManager;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;

/**
 * 文件写入工具
 * 支持 AI 通过工具调用的方式写入文件
 */
@Slf4j
public class FileWriteTool {

    private final VueTaskExecutionManager executionManager;

    /** 接入由 Spring 管理的执行会话，工具实例可供同应用的多个任务复用。 */
    public FileWriteTool(VueTaskExecutionManager executionManager) {
        this.executionManager = executionManager;
    }

    /**
     * 写入单个项目文件
     * 返回值刻意带上当前项目文件清单和悬空引用：模型的记忆窗口会被工具消息迅速挤满，
     * 清单让它知道"哪些文件已经存在"以免重复写，悬空引用让它知道"还缺哪些"以免漏写
     */
    @Tool("写入文件到项目内的指定相对路径（如 src/App.vue）。返回结果会附带当前项目文件清单（禁止重写清单里已存在且无需修改的文件）以及一份「被引用但项目里还不存在的文件」清单，看到该清单必须补写这些文件，否则项目无法构建")
    public String writeFile(
            @P("文件的相对路径")
            String relativeFilePath,
            @P("要写入文件的内容")
            String content,
            @ToolMemoryId Object memoryId
    ) {
        try {
            return executionManager.withProjectFiles(memoryId, projectFiles -> {
                String result = projectFiles.write(relativeFilePath, content);
                log.info("工具写入完成: {}", logSafe(relativeFilePath));
                return result;
            });
        } catch (IllegalArgumentException e) {
            // 路径/内容非法只回灌给模型自我纠正，不抛异常打断流
            String errorMessage = "写入被拒绝: " + logSafe(relativeFilePath) + "，原因: " + e.getMessage();
            log.warn(errorMessage);
            return errorMessage;
        } catch (Exception e) {
            String errorMessage = "文件写入失败: " + logSafe(relativeFilePath) + ", 错误: " + e.getMessage();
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
