package com.gyk.webforge.model.dto.vuetask;

/**
 * 一轮 Vue 消息流正常结束后的摘要，供协调器保存聊天并判断后续处理。
 *
 * @param aiResponse 聊天存储内容，文件操作只保留摘要，不重复保存文件正文
 * @param successfulMutationSeen 是否有成功的写入、修改或删除；实际源码变化仍需比较文件摘要
 * @param fakeToolNarration 是否检测到没有成功修改操作支撑的工具叙事
 */
public record VueTaskStreamResult(String aiResponse, boolean successfulMutationSeen, boolean fakeToolNarration) {
}
