package com.gyk.webforge.core.handler;

import cn.hutool.core.io.FileUtil;
import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.gyk.webforge.ai.model.message.AiResponseMessage;
import com.gyk.webforge.ai.model.message.StreamMessage;
import com.gyk.webforge.ai.model.message.StreamMessageTypeEnum;
import com.gyk.webforge.ai.model.message.ToolExecutedMessage;
import com.gyk.webforge.ai.model.message.ToolRequestMessage;
import com.gyk.webforge.constant.AppConstant;
import com.gyk.webforge.core.builder.VueProjectBuilder;
import com.gyk.webforge.model.dto.vuetask.VueTaskStreamResult;
import com.gyk.webforge.model.entity.User;
import com.gyk.webforge.model.enums.ChatHistoryMessageTypeEnum;
import com.gyk.webforge.service.ChatHistoryService;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/** Vue 消息流的展示、摘要和工具叙事校验；旧入口另外保留聊天入库与构建收尾。 */
@Slf4j
@Component
public class JsonMessageStreamHandler {

    private static final String FAKE_NARRATION_PERSISTED_NOTE =
            "\n\n[系统校验] 本轮未发生任何成功的文件修改工具调用，上文中的工具流程与结果未经实际修改验证。\n";

    private static final String FAKE_NARRATION_STREAM_NOTE =
            "\n\n⚠️ 系统校验：本轮没有检测到成功的文件修改操作，上面的\"修改\"未经实际修改验证（页面不会变化）。请重试，或换一种更具体的修改指令。\n\n";

    @Resource
    private VueProjectBuilder vueProjectBuilder;

    /** 兼容现有用户入口：复用公共解析，正常结束保存聊天，有成功修改时启动原目录构建。 */
    public Flux<String> handle(Flux<String> originFlux, ChatHistoryService chatHistoryService,
                               long appId, User loginUser) {
        return handleEvents(originFlux, result -> {
            chatHistoryService.addChatMessage(appId, result.aiResponse(),
                    ChatHistoryMessageTypeEnum.AI.getValue(), loginUser.getId());
            if (result.successfulMutationSeen()) {
                vueProjectBuilder.buildProjectAsync(AppConstant.vueProjectDir(appId));
            }
        }).doOnError(error -> chatHistoryService.addChatMessage(appId, "AI回复失败: " + error.getMessage(),
                ChatHistoryMessageTypeEnum.AI.getValue(), loginUser.getId()));
    }

    /**
     * 只整理事件并在正常结束时回调一次摘要，异常沿原流传播。
     * 每次订阅使用独立的收集状态；任务入口在外层共享，确保后台只执行一次。
     */
    public Flux<String> handleEvents(Flux<String> originFlux, Consumer<VueTaskStreamResult> onComplete) {
        Objects.requireNonNull(originFlux, "originFlux");
        Objects.requireNonNull(onComplete, "onComplete");
        return Flux.defer(() -> {
            StreamState state = new StreamState();
            return originFlux.map(state::accept).filter(StrUtil::isNotEmpty)
                    .concatWith(Flux.defer(() -> {
                        VueTaskStreamResult result = state.finish();
                        onComplete.accept(result);
                        return result.fakeToolNarration() ? Flux.just(FAKE_NARRATION_STREAM_NOTE) : Flux.empty();
                    }));
        });
    }

    /** 将实际工具名称转换为界面使用的中文名称。 */
    private static String describeTool(String toolName) {
        if (toolName == null) {
            return "工具";
        }
        return switch (toolName) {
            case "writeFile" -> "写入文件";
            case "readFile" -> "读取文件";
            case "modifyFile" -> "增量替换";
            case "deleteFile" -> "删除文件";
            case "readDir" -> "查看目录";
            default -> toolName;
        };
    }

    /** 一次订阅的全部临时状态，不在单例组件中共享，不依赖线程本地变量。 */
    private static final class StreamState {
        private final StringBuilder aiText = new StringBuilder();
        private final StringBuilder history = new StringBuilder();
        private final Set<String> selectedToolIds = new HashSet<>();
        private final Set<String> executedToolIds = new HashSet<>();
        private boolean successfulMutationSeen;

        /** 根据事件类型分派展示与摘要处理，未知类型不冒充有效工具操作。 */
        private String accept(String chunk) {
            StreamMessage message = JSONUtil.toBean(chunk, StreamMessage.class);
            StreamMessageTypeEnum type = StreamMessageTypeEnum.getEnumByValue(message.getType());
            if (type == null) {
                log.warn("忽略未知 Vue 流式消息类型: {}", message.getType());
                return "";
            }
            return switch (type) {
                case AI_RESPONSE -> acceptText(JSONUtil.toBean(chunk, AiResponseMessage.class));
                case TOOL_REQUEST -> acceptRequest(JSONUtil.toBean(chunk, ToolRequestMessage.class));
                case TOOL_EXECUTED -> acceptExecution(JSONUtil.toBean(chunk, ToolExecutedMessage.class));
            };
        }

        /** 文本同时进入展示内容和聊天摘要，单独保留 AI 原话供工具叙事校验。 */
        private String acceptText(AiResponseMessage message) {
            String text = Objects.toString(message.getData(), "");
            aiText.append(text);
            history.append(text);
            return text;
        }

        /** 同一工具请求的分片只展示一次选择提示，尚无 ID 的分片等待后续事件。 */
        private String acceptRequest(ToolRequestMessage message) {
            if (StrUtil.isBlank(message.getId()) || !selectedToolIds.add(message.getId())) {
                return "";
            }
            return "\n\n[选择工具] " + describeTool(message.getName()) + "\n\n";
        }

        /** 按实际执行结果识别成功，重复的工具执行事件不重复展示或写入摘要。 */
        private String acceptExecution(ToolExecutedMessage message) {
            if (StrUtil.isNotBlank(message.getId()) && !executedToolIds.add(message.getId())) {
                return "";
            }
            String name = Objects.toString(message.getName(), "");
            String result = Objects.toString(message.getResult(), "");
            // 当前工具返回文本，以后端固定成功前缀识别；模型的调用参数不能证明执行成功。
            boolean success = switch (name) {
                case "writeFile" -> result.startsWith("文件写入成功:") || result.startsWith("已覆盖已存在文件:");
                case "modifyFile" -> result.startsWith("文件修改成功:");
                case "deleteFile" -> result.startsWith("文件删除成功:");
                case "readFile" -> result.startsWith("已读取 ");
                case "readDir" -> result.startsWith("已存在的文件（项目相对路径）：")
                        || result.startsWith("项目目录结构:");
                default -> false;
            };
            JSONObject arguments = JSONUtil.parseObj(message.getArguments());
            String relativePath = arguments.getStr(name.equals("readDir") ? "relativeDirPath" : "relativeFilePath", "");
            if (!success) {
                String failure = "\n\n[工具未成功] " + describeTool(name) + " " + relativePath + "\n"
                        + (result.isBlank() ? "工具未返回可确认的成功结果" : result) + "\n\n";
                history.append(failure);
                return failure;
            }
            if (name.equals("readFile") || name.equals("readDir")) {
                return "";
            }
            successfulMutationSeen = true;
            return switch (name) {
                case "writeFile" -> displayWrite(relativePath, arguments.getStr("content", ""));
                case "modifyFile" -> displayModification(relativePath,
                        arguments.getStr("oldContent", ""), arguments.getStr("newContent", ""));
                case "deleteFile" -> {
                    String deletion = "\n\n[工具调用] 删除文件 " + relativePath + "\n\n";
                    history.append(deletion);
                    yield deletion;
                }
                default -> "";
            };
        }

        /** 写文件正文用于实时展示，聊天存储只保留文件名及内容长度。 */
        private String displayWrite(String relativePath, String content) {
            history.append(String.format("\n\n[工具调用] 写入文件 %s（%d 字符）\n\n", relativePath, content.length()));
            return String.format("\n\n[工具调用] 写入文件 %s\n```%s\n%s\n```\n\n",
                    relativePath, FileUtil.getSuffix(relativePath), content);
        }

        /** 修改前后的片段用于展示，聊天摘要不重复保存代码正文。 */
        private String displayModification(String relativePath, String oldContent, String newContent) {
            history.append(String.format("\n\n[工具调用] 增量替换 %s（%d → %d 字符）\n\n",
                    relativePath, oldContent.length(), newContent.length()));
            return String.format("\n\n[工具调用] 增量替换 %s\n旧内容：\n```\n%s\n```\n新内容：\n```\n%s\n```\n\n",
                    relativePath, oldContent, newContent);
        }

        /** 只检查 AI 原话中的伪造标记，工具失败结果不会被误当成 AI 伪造叙事。 */
        private VueTaskStreamResult finish() {
            boolean fake = !successfulMutationSeen
                    && (aiText.indexOf("[工具调用]") >= 0 || aiText.indexOf("<result>") >= 0);
            String response = history.toString();
            if (fake) {
                response += FAKE_NARRATION_PERSISTED_NOTE;
                log.warn("Vue 本轮未发生成功的文件修改，但 AI 回复包含工具叙事标记");
            }
            return new VueTaskStreamResult(response, successfulMutationSeen, fake);
        }
    }
}
