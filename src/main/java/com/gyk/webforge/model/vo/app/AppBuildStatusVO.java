package com.gyk.webforge.model.vo.app;

import lombok.Data;

import java.io.Serializable;

/**
 * 应用产物构建状态封装类
 */
@Data
public class AppBuildStatusVO implements Serializable {

    /**
     * 应用 id
     */
    private Long appId;

    /**
     * 构建状态：none / running / success / failed
     */
    private String status;

    /**
     * 构建失败原因（npm 的最后一段输出），成功或构建中为空
     */
    private String message;

    /**
     * 该状态产生时间（毫秒时间戳），未构建过为 0
     */
    private Long updatedAt;
}
