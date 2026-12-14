package com.gyk.webforge.model.vo.vuetask;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;

import java.time.LocalDateTime;

/**
 * 页面恢复和进度查询使用的 Vue 任务信息。
 *
 * @param taskId 当前查询的任务 ID
 * @param appId 任务所属的应用 ID
 * @param prompt 生成中或生成失败时用于恢复本轮用户请求
 * @param status 当前阶段或终态
 * @param attemptNo 当前执行尝试号
 * @param deadlineAt 当前阶段的 UTC 截止时间，终态时为空
 * @param errorCode 失败类型
 * @param errorSummary 失败原因摘要
 * @param createdAt UTC 创建时间
 * @param updatedAt UTC 最后更新时间
 * @param latestReadyTaskId 该应用最近成功的任务 ID，还没有成功版本时为空
 */
public record VueTaskProgressVO(Long taskId, Long appId,
                                @JsonInclude(JsonInclude.Include.NON_NULL) String prompt,
                                VueGenerationTaskStatus status, Long attemptNo,
                                LocalDateTime deadlineAt, String errorCode, String errorSummary,
                                LocalDateTime createdAt, LocalDateTime updatedAt, Long latestReadyTaskId) {
}
