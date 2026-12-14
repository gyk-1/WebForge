package com.gyk.webforge.monitor;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.io.Serial;
import java.io.Serializable;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MonitorContext implements Serializable {

    private String userId;

    private String appId;

    @Serial
    private static final long serialVersionUID = 1L;

    /**
     * 上下文缺失时的兜底实例：保证指标标签永不为 null（Micrometer tag 值不允许 null）
     */
    public static MonitorContext empty() {
        return MonitorContext.builder()
                .userId("unknown")
                .appId("unknown")
                .build();
    }
}
