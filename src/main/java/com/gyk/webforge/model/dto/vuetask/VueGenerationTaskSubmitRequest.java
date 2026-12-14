package com.gyk.webforge.model.dto.vuetask;

/**
 * 提交 Vue 任务所需的后端参数。
 *
 * @param appId 要生成或修改的应用 ID
 * @param userId 服务端从登录会话中取得的提交人 ID
 * @param requestId 客户端重发时沿用的请求 ID
 * @param prompt 用户的生成或修改指令
 * @param baseTaskId 显式指定的基准任务 ID，为空时由任务服务选择
 */
public record VueGenerationTaskSubmitRequest(long appId, long userId, String requestId, String prompt,
                                             Long baseTaskId) {
}
