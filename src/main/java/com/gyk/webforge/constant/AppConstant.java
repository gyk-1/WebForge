package com.gyk.webforge.constant;

/**
 * 应用常量
 */
public interface AppConstant {

    /**
     * 精选应用的优先级
     */
    Integer GOOD_APP_PRIORITY = 99;

    /**
     * 默认应用优先级
     */
    Integer DEFAULT_APP_PRIORITY = 0;

    /**
     * 应用生成目录
     */
    String CODE_OUTPUT_ROOT_DIR = System.getProperty("user.dir") + "/tmp/code_output";

    /**
     * Vue 工程产物目录前缀
     */
    String VUE_PROJECT_DIR_PREFIX = "vue_project_";

    /** 任务源码固定标记，存放在 project 的父目录，模型工具无法通过相对路径修改。 */
    String VUE_TASK_FROZEN_MARKER = ".frozen";

    /**
     * Vue 工程产物目录：写盘、构建、构建状态查询共用，避免各处再各拼一份字符串拼出两个真相
     */
    static String vueProjectDir(long appId) {
        return CODE_OUTPUT_ROOT_DIR + "/" + VUE_PROJECT_DIR_PREFIX + appId;
    }

    /**
     * 应用部署目录
     */
    String CODE_DEPLOY_ROOT_DIR = System.getProperty("user.dir") + "/tmp/code_deploy";

    /**
     * 应用部署域名
     */
    String CODE_DEPLOY_HOST = "http://localhost";
}
