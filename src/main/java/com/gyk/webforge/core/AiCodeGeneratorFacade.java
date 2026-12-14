package com.gyk.webforge.core;

import cn.hutool.json.JSONUtil;
import com.gyk.webforge.ai.AiCodeGeneratorService;
import com.gyk.webforge.ai.AiCodeGeneratorServiceFactory;
import com.gyk.webforge.ai.VueTaskExecutionManager;
import com.gyk.webforge.ai.model.HtmlCodeResult;
import com.gyk.webforge.ai.model.MultiFileCodeResult;
import com.gyk.webforge.ai.model.message.AiResponseMessage;
import com.gyk.webforge.ai.model.message.ToolExecutedMessage;
import com.gyk.webforge.ai.model.message.ToolRequestMessage;
import com.gyk.webforge.core.parser.CodeParserExecutor;
import com.gyk.webforge.core.handler.StreamHandlerExecutor;
import com.gyk.webforge.core.saver.CodeFileSaverExecutor;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.model.enums.CodeGenTypeEnum;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueTaskExecutionContext;
import com.gyk.webforge.model.dto.vuetask.VueTaskStreamResult;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.tool.ToolExecution;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.io.File;
import java.nio.file.Path;
import java.util.function.Consumer;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * AI 代码生成门面类，组合代码生成和保存功能
 */
@Service
@Slf4j
public class AiCodeGeneratorFacade {

    @Resource
    private AiCodeGeneratorServiceFactory aiCodeGeneratorServiceFactory;

    @Resource
    private VueTaskExecutionManager vueTaskExecutionManager;

    @Resource
    private StreamHandlerExecutor streamHandlerExecutor;

    /**
     * 使用协调器已经准备的工作目录启动一次生成，门面只绑定会话，不创建或复制目录。
     * 完成、异常和超时负责关闭会话；订阅取消不代表后台任务结束。
     * 同一个返回流只启动一次，事件转换复用旧入口，状态推进和源码冻结由协调器负责。
     */
    public Flux<String> generateVueTaskCodeStream(VueGenerationTaskClaim claim, Path projectDirectory) {
        return generateVueTaskCodeStream(claim, projectDirectory, ignored -> { });
    }

    /** 在传入目录绑定任务会话，通过统一执行器输出展示内容，并向协调器回调一次完成摘要。 */
    public Flux<String> generateVueTaskCodeStream(VueGenerationTaskClaim claim, Path projectDirectory,
                                                 Consumer<VueTaskStreamResult> onComplete) {
        Objects.requireNonNull(onComplete, "onComplete");
        AtomicReference<VueTaskExecutionContext> activeContext = new AtomicReference<>();
        Flux<String> rawEvents = Flux.create(sink -> {
            try {
                AiCodeGeneratorService aiService = aiCodeGeneratorServiceFactory
                        .getAiCodeGeneratorService(claim.appId(), CodeGenTypeEnum.VUE_PROJECT);
                VueTaskExecutionContext context = vueTaskExecutionManager
                        .bindMemoryAndWorkspace(claim, projectDirectory, aiService, sink::error);
                activeContext.set(context);
                try {
                    TokenStream tokenStream = aiService.generateVueProjectCodeStream(context, claim.prompt());
                    startTokenStream(tokenStream, sink, () -> {
                        if (vueTaskExecutionManager.complete(context)) {
                            sink.complete();
                        } else {
                            sink.error(new BusinessException(ErrorCode.OPERATION_ERROR, "Vue 生成会话已失效"));
                        }
                    }, error -> {
                        vueTaskExecutionManager.close(context);
                        sink.error(error);
                    });
                } catch (RuntimeException error) {
                    vueTaskExecutionManager.close(context);
                    sink.error(error);
                }
            } catch (RuntimeException error) {
                sink.error(error);
            }
        });
        return streamHandlerExecutor.doExecuteForTask(rawEvents, onComplete)
                .doOnError(error -> {
                    VueTaskExecutionContext context = activeContext.get();
                    if (context != null) {
                        vueTaskExecutionManager.close(context);
                    }
                })
                .replay(0).autoConnect(1);
    }

    /**
     * 统一入口：根据类型生成并保存代码
     *
     * @param userMessage     用户提示词
     * @param codeGenTypeEnum 生成类型
     * @param appId           应用ID
     * @return 保存的目录
     */
    public File generateAndSaveCode(String userMessage, CodeGenTypeEnum codeGenTypeEnum, Long appId) {
        if (codeGenTypeEnum == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "生成类型不能为空");
        }
        //根据appId获取对应的aiCodeGeneratorService
        AiCodeGeneratorService aiCodeGeneratorService = aiCodeGeneratorServiceFactory.getAiCodeGeneratorService(appId);
        return switch (codeGenTypeEnum) {
            case HTML -> {
                HtmlCodeResult result = aiCodeGeneratorService.generateHtmlCode(userMessage);
                yield CodeFileSaverExecutor.executeSaver(result, CodeGenTypeEnum.HTML, appId);
            }
            case MULTI_FILE -> {
                MultiFileCodeResult result = aiCodeGeneratorService.generateMultiFileCode(userMessage);
                yield CodeFileSaverExecutor.executeSaver(result, CodeGenTypeEnum.MULTI_FILE, appId);
            }
            default -> {
                String errorMessage = "不支持的生成类型：" + codeGenTypeEnum.getValue();
                throw new BusinessException(ErrorCode.SYSTEM_ERROR, errorMessage);
            }
        };
    }

    /**
     * 统一入口：根据类型生成并保存代码（流式）
     *
     * @param userMessage     用户提示词
     * @param codeGenTypeEnum 生成类型
     * @param appId           应用ID
     * @return 保存的目录
     */
    public Flux<String> generateAndSaveCodeStream(String userMessage, CodeGenTypeEnum codeGenTypeEnum, Long appId) {
        if (codeGenTypeEnum == null) {
            throw new BusinessException(ErrorCode.PARAMS_ERROR, "生成类型不能为空");
        }
        //根据appId和生成类型获取对应的aiCodeGeneratorService
        AiCodeGeneratorService aiCodeGeneratorService = aiCodeGeneratorServiceFactory.getAiCodeGeneratorService(appId, codeGenTypeEnum);
        return switch (codeGenTypeEnum) {
            case HTML -> {
                Flux<String> codeStream = aiCodeGeneratorService.generateHtmlCodeStream(userMessage);
                yield processCodeStream(codeStream, CodeGenTypeEnum.HTML, appId);
            }
            case MULTI_FILE -> {
                Flux<String> codeStream = aiCodeGeneratorService.generateMultiFileCodeStream(userMessage);
                yield processCodeStream(codeStream, CodeGenTypeEnum.MULTI_FILE, appId);
            }
            case VUE_PROJECT -> {
                TokenStream tokenStream = aiCodeGeneratorService.generateVueProjectCodeStream(appId, userMessage);
                yield processTokenStream(tokenStream);
            }
            default -> {
                String errorMessage = "不支持的生成类型：" + codeGenTypeEnum.getValue();
                throw new BusinessException(ErrorCode.SYSTEM_ERROR, errorMessage);
            }
        };
    }

    /**
     * 通用流式代码处理方法
     *
     * @param codeStream  代码流
     * @param codeGenType 代码生成类型
     * @param appId     应用ID
     * @return 流式响应
     */
    private Flux<String> processCodeStream(Flux<String> codeStream, CodeGenTypeEnum codeGenType, Long appId) {
        // 字符串拼接器，用于当流式返回所有的代码之后，再保存代码
        StringBuilder codeBuilder = new StringBuilder();
        return codeStream.doOnNext(chunk -> {
            // 实时收集代码片段
            codeBuilder.append(chunk);
        }).doOnComplete(() -> {
            // 流式返回完成后，保存代码
            try {
                String completeCode = codeBuilder.toString();
                // 使用执行器解析代码
                Object parsedResult = CodeParserExecutor.executeParser(completeCode, codeGenType);
                // 使用执行器保存代码
                File saveDir = CodeFileSaverExecutor.executeSaver(parsedResult, codeGenType, appId);
                log.info("保存成功，目录为：{}", saveDir.getAbsolutePath());
            } catch (Exception e) {
                log.error("保存失败: {}", e.getMessage());
            }
        });
    }

    /**
     * 将 TokenStream 转换为 Flux<String>，并传递工具调用信息
     *
     * @param tokenStream TokenStream 对象
     * @return Flux<String> 流式响应
     */
    private Flux<String> processTokenStream(TokenStream tokenStream) {
        return Flux.create(sink -> startTokenStream(tokenStream, sink, sink::complete, sink::error));
    }

    /** 为新旧入口转换相同的文本和工具事件，把真正的执行结束交给调用方处理。 */
    private void startTokenStream(TokenStream tokenStream, FluxSink<String> sink,
                                   Runnable onComplete, Consumer<Throwable> onError) {
        tokenStream.onPartialResponse((String partialResponse) -> {
                    AiResponseMessage aiResponseMessage = new AiResponseMessage(partialResponse);
                    sink.next(JSONUtil.toJsonStr(aiResponseMessage));
                })
                .onPartialToolExecutionRequest((index, toolExecutionRequest) -> {
                    ToolRequestMessage toolRequestMessage = new ToolRequestMessage(toolExecutionRequest);
                    sink.next(JSONUtil.toJsonStr(toolRequestMessage));
                })
                .onToolExecuted((ToolExecution toolExecution) -> {
                    ToolExecutedMessage toolExecutedMessage = new ToolExecutedMessage(toolExecution);
                    sink.next(JSONUtil.toJsonStr(toolExecutedMessage));
                })
                .onCompleteResponse((ChatResponse response) -> onComplete.run())
                .onError(onError)
                .start();
    }

}
