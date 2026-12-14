package com.gyk.webforge.model.dto.vuetask;

import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import java.time.LocalDateTime;

/** 扫描时观察到的状态、尝试号和截止时间共同标识这一轮过期执行。 */
public record VueExpiredTask(long id, long appId, VueGenerationTaskStatus status, long attemptNo,
                             LocalDateTime deadlineAt, String sourceRef, int buildRecoveryCount) {}
