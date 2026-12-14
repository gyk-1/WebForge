package com.gyk.webforge.core.coordinator;

import com.gyk.webforge.core.AiCodeGeneratorFacade;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.ThrowUtils;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueTaskStreamResult;
import com.gyk.webforge.model.enums.ChatHistoryMessageTypeEnum;
import com.gyk.webforge.service.ChatHistoryService;
import com.gyk.webforge.service.VueGenerationTaskService;
import com.gyk.webforge.service.VueTaskEventService;
import com.gyk.webforge.service.VueTaskWorkspaceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** 生成主流程按领取、准备、生成、比较、固定、提交的顺序执行。 */
@Service
@Slf4j
public class VueGenerationCoordinator {

    private final VueGenerationTaskService taskService;
    private final VueTaskWorkspaceService workspaceService;
    private final AiCodeGeneratorFacade generator;
    private final ChatHistoryService chatHistoryService;
    private final VueTaskEventService taskEvents;
    private final TransactionTemplate transaction;
    private final int generationTimeoutSeconds;
    private final int buildQueueTimeoutSeconds;

    /** 注入已有服务，结果和聊天使用独立短事务，生成阶段不持有数据库事务。 */
    public VueGenerationCoordinator(VueGenerationTaskService taskService,
                                         VueTaskWorkspaceService workspaceService,
                                         AiCodeGeneratorFacade generator,
                                         ChatHistoryService chatHistoryService,
                                         VueTaskEventService taskEvents,
                                         PlatformTransactionManager transactionManager,
                                         @Value("${web-forge.vue-task.generation-timeout-seconds:300}") int generationTimeoutSeconds,
                                         @Value("${web-forge.vue-task.build-queue-timeout-seconds:120}") int buildQueueTimeoutSeconds) {
        ThrowUtils.throwIf(generationTimeoutSeconds <= 0 || buildQueueTimeoutSeconds <= 0,
                ErrorCode.PARAMS_ERROR, "任务阶段超时时间必须大于零");
        this.taskService = taskService;
        this.workspaceService = workspaceService;
        this.generator = generator;
        this.chatHistoryService = chatHistoryService;
        this.taskEvents = taskEvents;
        this.generationTimeoutSeconds = generationTimeoutSeconds;
        this.buildQueueTimeoutSeconds = buildQueueTimeoutSeconds;
        transaction = new TransactionTemplate(transactionManager);
        transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /** 后台消费者线程按顺序完成一轮生成；暂停调用方事务，AI 与文件操作均在事务外。 */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void execute(long taskId) {
        // 1. 先领取，重复消费、已完成或过期的任务不再调用 AI。
        Optional<VueGenerationTaskClaim> claimed = taskService.claimGeneration(taskId, generationTimeoutSeconds);
        if (claimed.isEmpty()) {
            return;
        }
        VueGenerationTaskClaim claim = claimed.get();
        VueTaskStreamResult result;
        String sourceRef;
        try {
            // 2. 准备独立目录，记录生成前的内容指纹。
            Path project = workspaceService.prepareWorkspace(claim);
            String beforeHash = workspaceService.calculateSourceHash(project);

            // 3. 将已准备的目录交给门面绑定会话并生成，等待结束后取得一次消息摘要。
            AtomicReference<VueTaskStreamResult> summary = new AtomicReference<>();
            generator.generateVueTaskCodeStream(claim, project, summary::set)
                    .bufferTimeout(32, Duration.ofMillis(100), true)
                    .publishOn(Schedulers.boundedElastic(), 1)
                    .doOnNext(previewWriter(taskId))
                    .blockLast();
            result = summary.get();
            ThrowUtils.throwIf(result == null, ErrorCode.SYSTEM_ERROR, "生成结束但未取得消息摘要");

            // 4. 按文件内容判断变化，成功写回相同内容也属于 NO_CHANGE。
            String afterHash = workspaceService.calculateSourceHash(project);
            sourceRef = beforeHash.equals(afterHash) ? null : workspaceService.freezeSource(claim, afterHash);
        } catch (DataAccessException | TransactionException databaseError) {
            // 数据库故障交给调用方处理，不伪装成模型失败或正常消费结束。
            throw databaseError;
        } catch (RuntimeException generationError) {
            // 5. 生成或文件操作失败时，也必须先通过状态与尝试号校验才能保存聊天。
            String message = generationError.getMessage();
            if (message == null || message.isBlank()) {
                message = "Vue 生成执行失败";
            }
            String errorSummary = message.substring(0,
                    message.offsetByCodePoints(0, Math.min(1024, message.codePointCount(0, message.length()))));
            boolean committed = Boolean.TRUE.equals(transaction.execute(status -> {
                boolean accepted = taskService.failGeneration(claim.taskId(), claim.attemptNo(), "GENERATION_FAILED", errorSummary);
                if (accepted) {
                    saveMessages(claim, "AI回复失败: " + errorSummary);
                }
                return accepted;
            }));
            if (committed) {
                finishPreview(taskId);
            }
            log.warn("Vue 生成执行失败，taskId={}, attemptNo={}", claim.taskId(), claim.attemptNo(), generationError);
            return;
        }

        // 6. 状态与两条聊天同事务提交；超时或旧尝试更新零行时不写聊天。
        boolean committed = Boolean.TRUE.equals(transaction.execute(status -> {
            boolean accepted = sourceRef == null
                    ? taskService.completeGenerationWithoutChanges(claim.taskId(), claim.attemptNo())
                    : taskService.completeGeneration(claim.taskId(), claim.attemptNo(), sourceRef, buildQueueTimeoutSeconds);
            if (accepted) {
                saveMessages(claim, result.aiResponse());
            }
            return accepted;
        }));
        if (committed) {
            finishPreview(taskId);
        }
    }

    /** 实时预览可以降级。一次缓存故障后停写本轮，避免逐片重试或给浏览器追加有缺口的增量。 */
    private Consumer<List<String>> previewWriter(long taskId) {
        return new Consumer<>() {
            private boolean available = true;

            @Override
            public void accept(List<String> chunks) {
                if (available) {
                    try {
                        taskEvents.append(taskId, String.join("", chunks));
                    } catch (DataAccessException error) {
                        available = false;
                        log.warn("实时输出暂不可用，继续生成并保存最终聊天，taskId={}", taskId, error);
                    }
                }
            }
        };
    }

    private void finishPreview(long taskId) {
        try {
            taskEvents.finish(taskId);
        } catch (DataAccessException error) {
            log.warn("实时输出结束通知失败，页面可通过已提交的任务状态恢复聊天，taskId={}", taskId, error);
        }
    }

    /** 成功与失败收尾共用这两次写入，任一保存失败都回滚外层状态更新和全部聊天。 */
    private void saveMessages(VueGenerationTaskClaim claim, String aiResponse) {
        ThrowUtils.throwIf(!chatHistoryService.addChatMessage(claim.appId(), claim.prompt(),
                        ChatHistoryMessageTypeEnum.USER.getValue(), claim.userId()),
                ErrorCode.SYSTEM_ERROR, "保存用户消息失败");
        String response = aiResponse == null || aiResponse.isBlank() ? "本轮生成结束，未返回文本回复。" : aiResponse;
        ThrowUtils.throwIf(!chatHistoryService.addChatMessage(claim.appId(), response,
                        ChatHistoryMessageTypeEnum.AI.getValue(), claim.userId()),
                ErrorCode.SYSTEM_ERROR, "保存 AI 消息失败");
    }
}
