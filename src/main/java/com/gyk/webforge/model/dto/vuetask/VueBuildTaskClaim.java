package com.gyk.webforge.model.dto.vuetask;

import java.time.LocalDateTime;

/**
 * 领取成功后交给构建执行者的凭证和源码引用。
 *
 * @param taskId 领取成功的任务 ID
 * @param attemptNo 本次构建的尝试号，回写结果时原样传回
 * @param appId 任务所属的应用 ID
 * @param sourceRef 本次构建使用的冻结源码引用
 * @param deadlineAt 本次构建的 UTC 截止时间
 */
public record VueBuildTaskClaim(long taskId, long attemptNo, long appId, String sourceRef,
                                LocalDateTime deadlineAt) {
}
