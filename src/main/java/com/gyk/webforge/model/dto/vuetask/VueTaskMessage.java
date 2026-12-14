package com.gyk.webforge.model.dto.vuetask;

/** MQ 仅携带任务 ID，具体阶段由主题区分，业务输入和执行资格从数据库取得。 */
public record VueTaskMessage(String taskId) {

    /** 消息 ID 使用字符串表示，拒绝空值、负数、前导零及超出 long 范围的输入。 */
    public VueTaskMessage {
        if (taskId == null || !taskId.matches("[1-9][0-9]{0,18}")) {
            throw new IllegalArgumentException("MQ 任务 ID 无效");
        }
        try {
            Long.parseLong(taskId);
        } catch (NumberFormatException error) {
            throw new IllegalArgumentException("MQ 任务 ID 超出范围", error);
        }
    }

    /** 将已校验的任务 ID 转为后端执行接口需要的 long。 */
    public long taskIdAsLong() {
        return Long.parseLong(taskId);
    }
}
