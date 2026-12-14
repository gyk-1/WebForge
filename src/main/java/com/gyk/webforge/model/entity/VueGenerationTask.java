package com.gyk.webforge.model.entity;

import com.gyk.webforge.model.enums.VueGenerationTaskBaseKind;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.mybatisflex.annotation.Id;
import com.mybatisflex.annotation.KeyType;
import com.mybatisflex.annotation.Table;
import com.mybatisflex.core.keygen.KeyGenerators;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Table("vue_generation_task")
public class VueGenerationTask {

    @Id(keyType = KeyType.Generator, value = KeyGenerators.snowFlakeId)
    private Long id;

    private Long appId;
    private Long userId;
    private String requestId;
    private String requestHash;
    private String prompt;

    private VueGenerationTaskBaseKind baseKind;
    private Long baseTaskId;

    private VueGenerationTaskStatus status;
    private Long attemptNo;
    private Integer buildRecoveryCount;
    private LocalDateTime deadlineAt;

    private String sourceRef;
    private String distRef;
    private String errorCode;
    private String errorSummary;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
}
