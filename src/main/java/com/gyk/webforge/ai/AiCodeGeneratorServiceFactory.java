package com.gyk.webforge.ai;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.gyk.webforge.ai.guardrail.PromptSafetyInputGuardrail;
import com.gyk.webforge.ai.memory.CompressingChatMemory;
import com.gyk.webforge.ai.tools.*;
import com.gyk.webforge.model.enums.CodeGenTypeEnum;
import com.gyk.webforge.model.dto.vuetask.VueTaskExecutionContext;
import com.gyk.webforge.monitor.MonitorContextHolder;
import com.gyk.webforge.service.ChatHistoryService;
import com.gyk.webforge.utils.SpringContextUtil;
import dev.langchain4j.community.store.memory.chat.redis.RedisChatMemoryStore;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.service.AiServices;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Objects;

/**
 * AI 服务创建工厂
 */
@Configuration
@Slf4j
public class AiCodeGeneratorServiceFactory {

    /**
     * 单次 Vue 生成的工具调用轮次上限
     * 提示词约束文件数小于 30，再留出少量重写余量
     */
    private static final int MAX_VUE_TOOL_INVOCATIONS = 40;

    /**
     * HTML / MULTI_FILE 的对话窗口条数（保持原行为）
     */
    private static final int DEFAULT_MEMORY_WINDOW = 20;

    /**
     * Vue 模式的对话窗口条数：旧轮次正文已被压缩成占位符，同样的钱能装下更多文件
     */
    private static final int VUE_MEMORY_WINDOW = 40;

    /**
     * Vue 模式保留最近几轮工具调用的文件全文
     */
    private static final int VUE_KEEP_FULL_TOOL_ROUNDS = 2;

    /**
     * 从数据库回灌历史消息的条数
     */
    private static final int HISTORY_LOAD_MAX = 20;

    @Resource(name = "openAiChatModel")
    private ChatModel chatModel;

    @Resource
    private RedisChatMemoryStore redisChatMemoryStore;

    @Resource
    private ChatHistoryService chatHistoryService;

    @Resource
    private VueTaskExecutionManager vueTaskExecutionManager;


    /**
     * 默认提供一个 Bean，兼容旧版本
     */
    @Bean
    public AiCodeGeneratorService aiCodeGeneratorService() {
        return getAiCodeGeneratorService(0L);
    }

    /**
     * AI 服务实例缓存
     * 缓存策略：
     * - 最大缓存 1000 个实例
     * - 写入后 30 分钟过期
     * - 访问后 10 分钟过期
     */
    private final Cache<String, AiCodeGeneratorService> serviceCache = Caffeine.newBuilder()
            .maximumSize(1000)
            .expireAfterWrite(Duration.ofMinutes(30))
            .expireAfterAccess(Duration.ofMinutes(10))
            .removalListener((key, value, cause) -> {
                log.debug("AI 服务实例被移除，appId: {}, 原因: {}", key, cause);
            })
            .build();

    /**
     * 根据 appId 获取服务（带缓存）默认 HTML
     */
    public AiCodeGeneratorService getAiCodeGeneratorService(Long appId) {
        return getAiCodeGeneratorService(appId, CodeGenTypeEnum.HTML);
    }

    /**
     * 根据 appId 获取服务（带缓存）
     */
    public AiCodeGeneratorService getAiCodeGeneratorService(Long appId, CodeGenTypeEnum codeGenType) {
        String cacheKey = buildCacheKey(appId, codeGenType);
        return serviceCache.get(cacheKey, key -> createAiCodeGeneratorService(appId, codeGenType));
    }

    /**
     * 创建新的 AI 服务实例
     */
    private AiCodeGeneratorService createAiCodeGeneratorService(Long appId, CodeGenTypeEnum codeGenType) {
        log.info("为 appId: {} 创建新的 AI 服务实例，代码生成类型: {}", appId, codeGenType);
        // 根据 appId 构建独立的对话记忆
        boolean vueProject = codeGenType == CodeGenTypeEnum.VUE_PROJECT;
        MessageWindowChatMemory chatMemory = MessageWindowChatMemory
                .builder()
                .id(appId)
                .chatMemoryStore(redisChatMemoryStore)
                .maxMessages(vueProject ? VUE_MEMORY_WINDOW : DEFAULT_MEMORY_WINDOW)
                .build();
        // 加载对话历史
        chatHistoryService.loadChatHistoryToMemory(appId, chatMemory, HISTORY_LOAD_MAX);
        // 工具循环的历史里带着文件全文，喂给模型前把旧轮次的正文换成占位符
        ChatMemory vueChatMemory = new CompressingChatMemory(chatMemory, VUE_KEEP_FULL_TOOL_ROUNDS);
        return switch (codeGenType) {
            case HTML -> {
                StreamingChatModel openAiStreamingChatModel = SpringContextUtil.getBean("streamingChatModelPrototype", StreamingChatModel.class);
                // 实例创建在当前请求线程上，把 ThreadLocal 里的监控上下文绑到模型实例，
                // 后续 chat()/listener 回调换线程时也能取回
                MonitorContextHolder.bindToModel(openAiStreamingChatModel);
                yield AiServices.builder(AiCodeGeneratorService.class)
                        .chatModel(chatModel)
                        .streamingChatModel(openAiStreamingChatModel)
                        .chatMemory(chatMemory)
                        .build();
            }
            case MULTI_FILE -> {
                StreamingChatModel openAiStreamingChatModel = SpringContextUtil.getBean("streamingChatModelPrototype", StreamingChatModel.class);
                MonitorContextHolder.bindToModel(openAiStreamingChatModel);
                yield AiServices.builder(AiCodeGeneratorService.class)
                        .chatModel(chatModel)
                        .streamingChatModel(openAiStreamingChatModel)
                        .chatMemory(chatMemory)
                        .build();
            }
            case VUE_PROJECT -> {
                StreamingChatModel reasoningStreamingChatModel = SpringContextUtil.getBean("reasoningStreamingChatModelPrototype", StreamingChatModel.class);
                MonitorContextHolder.bindToModel(reasoningStreamingChatModel);
                yield AiServices.builder(AiCodeGeneratorService.class)
                        .chatModel(chatModel)
                        .streamingChatModel(reasoningStreamingChatModel)
                        .chatMemoryProvider(memoryId -> {
                            if (memoryId instanceof VueTaskExecutionContext context) {
                                if (!Objects.equals(appId, context.appId())) {
                                    throw new IllegalArgumentException("任务上下文不属于当前 AIService 的应用");
                                }
                                return vueTaskExecutionManager.memory(context);
                            }
                            if (!Objects.equals(appId, memoryId)) {
                                throw new IllegalArgumentException("应用 ID 不匹配");
                            }
                            return vueChatMemory;
                        })
                        .tools(new FileWriteTool(vueTaskExecutionManager), new FileReadTool(vueTaskExecutionManager),
                                new FileModifyTool(vueTaskExecutionManager), new FileDeleteTool(vueTaskExecutionManager),
                                new FileDirReadTool(vueTaskExecutionManager))
                        //添加输入护轨（类似前置拦截器）
                        .inputGuardrails(new PromptSafetyInputGuardrail())
                        // 工具循环护栏：模型失忆时会连续重复写文件并无限烧 token，超过上限直接停流
                        .maxSequentialToolsInvocations(MAX_VUE_TOOL_INVOCATIONS)
                        .hallucinatedToolNameStrategy(toolExecutionRequest -> ToolExecutionResultMessage.from(
                                toolExecutionRequest, "Error: there is no tool named '" + toolExecutionRequest.name() + "'"
                        ))
                        .build();
            }
            default -> throw new IllegalArgumentException("Unknown code gen type: " + codeGenType);
        };
    }

    /** 使用应用与生成类型作为缓存键，同应用的不同任务复用同一个代理和模型实例。 */
    private String buildCacheKey(Long appId, CodeGenTypeEnum codeGenType) {
        return appId + "_" + codeGenType;
    }
}
