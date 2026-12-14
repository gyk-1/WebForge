package com.gyk.webforge.model.dto.vuetask;

import com.gyk.webforge.model.enums.VueGenerationTaskBaseKind;

import java.time.LocalDateTime;

/**
 * 领取成功后交给生成执行者的凭证和输入。
 *
 * @param taskId 领取成功的任务 ID
 * @param attemptNo 本次生成的尝试号，回写结果时原样传回
 * @param appId 任务所属的应用 ID
 * @param userId 提交人 ID
 * @param prompt 用户的生成或修改指令
 * @param baseKind 源码起点的类型
 * @param baseTaskId 起点为任务版本时对应的任务 ID
 * @param deadlineAt 本次生成的 UTC 截止时间
 */
public record VueGenerationTaskClaim(long taskId, long attemptNo, long appId, long userId, String prompt,
                                     VueGenerationTaskBaseKind baseKind, Long baseTaskId, LocalDateTime deadlineAt) {
}
