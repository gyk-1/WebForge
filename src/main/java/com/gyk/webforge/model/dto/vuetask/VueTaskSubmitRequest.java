package com.gyk.webforge.model.dto.vuetask;

/** 用户提交参数，身份由登录会话提供，不能从请求体指定 userId。 */
public record VueTaskSubmitRequest(long appId, String requestId, String prompt, Long baseTaskId) {
}
