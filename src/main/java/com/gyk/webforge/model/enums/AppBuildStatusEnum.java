package com.gyk.webforge.model.enums;

import cn.hutool.core.util.ObjUtil;
import lombok.Getter;

/**
 * Vue 项目构建状态枚举（前端轮询预览就绪与否用）
 */
@Getter
public enum AppBuildStatusEnum {

    NONE("未构建", "none"),
    RUNNING("构建中", "running"),
    SUCCESS("构建成功", "success"),
    FAILED("构建失败", "failed");

    private final String text;
    private final String value;

    AppBuildStatusEnum(String text, String value) {
        this.text = text;
        this.value = value;
    }

    /**
     * 根据 value 获取枚举
     *
     * @param value 枚举值的value
     * @return 枚举值
     */
    public static AppBuildStatusEnum getEnumByValue(String value) {
        if (ObjUtil.isEmpty(value)) {
            return null;
        }
        for (AppBuildStatusEnum anEnum : AppBuildStatusEnum.values()) {
            if (anEnum.value.equals(value)) {
                return anEnum;
            }
        }
        return null;
    }
}
