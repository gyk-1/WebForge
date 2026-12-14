package com.gyk.webforge.ai.tools;

import com.gyk.webforge.ai.VueTaskExecutionManager;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolMemoryId;
import lombok.extern.slf4j.Slf4j;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 文件局部修改工具
 * 用新内容替换文件中的指定旧内容，是小步增量修改的落盘通道
 */
@Slf4j
public class FileModifyTool {

    private final VueTaskExecutionManager executionManager;

    /** 使用共享管理器为每次增量修改锁定正确的执行会话。 */
    public FileModifyTool(VueTaskExecutionManager executionManager) {
        this.executionManager = executionManager;
    }

    /** 只在当前任务目录内替换唯一匹配的片段。 */
    @Tool("修改已存在文件的内容：把文件中的 oldContent 原样替换为 newContent。"
            + "oldContent 必须与文件真实内容逐字一致（含缩进和换行），请先用 FileReadTool 读取；"
            + "只替换选中修改所需的最小片段，不要用它重写整个文件")
    public String modifyFile(
            @P("文件的相对路径，例如 src/components/Header.vue")
            String relativeFilePath,
            @P("要被替换的旧内容，必须在文件中唯一出现")
            String oldContent,
            @P("替换后的新内容")
            String newContent,
            @ToolMemoryId Object memoryId
    ) {
        try {
            return executionManager.withProjectFiles(memoryId, projectFiles -> {
                Path target = projectFiles.resolve(relativeFilePath);
                if (!Files.exists(target)) {
                    return "修改失败: 文件不存在 - " + logSafe(relativeFilePath) + "，请先查看项目文件清单确认路径";
                }
                if (oldContent == null || oldContent.isEmpty()) {
                    return "修改失败: oldContent 不能为空";
                }
                String originalContent = Files.readString(target, StandardCharsets.UTF_8);
                int first = originalContent.indexOf(oldContent);
                if (first < 0) {
                    return "修改失败: 在 " + logSafe(relativeFilePath)
                            + " 中找不到指定的 oldContent，请用 FileReadTool 读取文件真实内容后原样重试（注意缩进与换行）";
                }
                if (originalContent.indexOf(oldContent, first + 1) >= 0) {
                    return "修改失败: oldContent 在文件中出现多次，无法确定替换哪一处，请扩大 oldContent 的上下文使其唯一";
                }
                String updatedContent = originalContent.substring(0, first)
                        + newContent
                        + originalContent.substring(first + oldContent.length());
                // 复用 write() 的内容上限与文件清单/悬空引用校验
                String writeResult = projectFiles.write(relativeFilePath, updatedContent);
                log.info("成功修改文件: {}, {} -> {} 字符", target.toAbsolutePath(),
                        originalContent.length(), updatedContent.length());
                return "文件修改成功: " + logSafe(relativeFilePath) + "（" + originalContent.length()
                        + " → " + updatedContent.length() + " 字符）\n" + writeResult;
            });
        } catch (IllegalArgumentException e) {
            String errorMessage = "修改被拒绝: " + logSafe(relativeFilePath) + "，原因: " + e.getMessage();
            log.warn(errorMessage);
            return errorMessage;
        } catch (Exception e) {
            String errorMessage = "文件修改失败: " + logSafe(relativeFilePath) + ", 错误: " + e.getMessage();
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
