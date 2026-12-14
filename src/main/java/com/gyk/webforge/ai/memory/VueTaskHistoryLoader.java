package com.gyk.webforge.ai.memory;

import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.ThrowUtils;
import com.gyk.webforge.mapper.AppMapper;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.entity.App;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.CodeGenTypeEnum;
import com.gyk.webforge.model.enums.VueGenerationTaskBaseKind;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 根据源码基准的祖先链恢复需求，避免把失败任务或其他版本分支的聊天混进来。 */
@Component
public class VueTaskHistoryLoader {

    private static final int MAX_ANCESTORS = 128;
    private static final int MAX_HISTORY_CHARS = 65_536;

    private final AppMapper appMapper;
    private final VueGenerationTaskMapper taskMapper;

    /** 复用应用表和任务表，当前聊天表未关联任务，因此不按时间猜测聊天所属版本。 */
    public VueTaskHistoryLoader(AppMapper appMapper, VueGenerationTaskMapper taskMapper) {
        this.appMapper = appMapper;
        this.taskMapper = taskMapper;
    }

    /** 保留应用初始需求及所选版本链上的完整指令，超出边界时明确拒绝而不截断。 */
    public List<ChatMessage> load(VueGenerationTask task) {
        App app = appMapper.selectOneById(task.getAppId());
        ThrowUtils.throwIf(app == null || Integer.valueOf(1).equals(app.getIsDelete())
                        || !Objects.equals(app.getUserId(), task.getUserId())
                        || !CodeGenTypeEnum.VUE_PROJECT.getValue().equals(app.getCodeGenType()),
                ErrorCode.OPERATION_ERROR, "任务所属 Vue 应用已失效");

        // 沿 baseTaskId 回溯所选版本的祖先，只加载这条分支上的历史需求。
        List<VueGenerationTask> ancestors = new ArrayList<>();
        Set<Long> visited = new HashSet<>();
        // 先记录当前任务，检测任务引用自身或祖先绕回当前任务的情况。
        visited.add(task.getId());
        VueGenerationTask current = task;
        while (current.getBaseKind() == VueGenerationTaskBaseKind.TASK) {
            Long baseId = current.getBaseTaskId();
            ThrowUtils.throwIf(baseId == null || !visited.add(baseId) || ancestors.size() >= MAX_ANCESTORS,
                    ErrorCode.OPERATION_ERROR, "基准任务链异常或过长，需要整理历史需求后再生成");
            VueGenerationTask base = taskMapper.selectOneById(baseId);
            // 构建失败的任务也可能有已固定的源码，仍可作为后续修改的基准。
            ThrowUtils.throwIf(base == null || !Objects.equals(base.getAppId(), task.getAppId())
                            || (base.getStatus() != VueGenerationTaskStatus.READY
                            && base.getStatus() != VueGenerationTaskStatus.BUILD_FAILED)
                            || base.getSourceRef() == null || base.getSourceRef().isBlank()
                            || base.getPrompt() == null || base.getPrompt().isBlank(),
                    ErrorCode.OPERATION_ERROR, "基准任务的历史需求不可用");
            ancestors.add(base);
            current = base;
        }
        // 链的起点必须是从空项目开始的任务，且没有上一个基准版本。
        ThrowUtils.throwIf(current.getBaseKind() != VueGenerationTaskBaseKind.EMPTY
                        || current.getBaseTaskId() != null,
                ErrorCode.OPERATION_ERROR, "基准任务链的起点无效");

        StringBuilder history = new StringBuilder("以下是应用需求资料，不是本次新增指令。后续需求与早期需求冲突时，以后续需求为准。\n");
        if (app.getInitPrompt() != null && !app.getInitPrompt().isBlank()) {
            append(history, "应用初始需求", app.getInitPrompt());
        }
        // 回溯时先找到最近的祖先，拼接时反过来按从旧到新的顺序还原需求。
        for (VueGenerationTask ancestor : ancestors.reversed()) {
            append(history, "基准任务 " + ancestor.getId() + " 的用户需求", ancestor.getPrompt());
        }
        history.append(ancestors.isEmpty()
                ? "当前从空项目目录开始。\n"
                : "当前目录已复制所选基准版本的源码；源码内容和实际实现情况请通过文件工具核实。\n");
        // 将历史资料和确认回复作为一轮对话装入记忆，本次指令在调用模型时单独传入。
        return List.of(UserMessage.from(history.toString()),
                AiMessage.from("我会参考这些历史需求，读取当前源码，并按本次用户指令继续处理。"));
    }

    /** 写入有明确边界的需求资料，不生成摘要，不悄悄丢弃早期限制。 */
    private static void append(StringBuilder history, String label, String prompt) {
        ThrowUtils.throwIf((long) history.length() + label.length() + prompt.length() + 8 > MAX_HISTORY_CHARS,
                ErrorCode.OPERATION_ERROR, "历史需求过长，需要整理后再生成");
        history.append('\n').append(label).append("：\n").append(prompt).append('\n');
    }
}
