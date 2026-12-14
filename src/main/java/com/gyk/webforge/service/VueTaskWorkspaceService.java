package com.gyk.webforge.service;

import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;

import java.nio.file.Path;

/** 为 Vue 生成执行者准备按任务及尝试号隔离的源码目录。 */
public interface VueTaskWorkspaceService {

    /**
     * 根据有效领取凭证准备源码，重复调用复用已经完整准备的目录；已固定的目录拒绝重新编辑。
     *
     * @param claim 当前生成执行者持有的领取凭证
     * @return 本次生成可以读写的项目目录
     */
    Path prepareWorkspace(VueGenerationTaskClaim claim);

    /** 按相对文件路径和内容计算 SHA-256，忽略依赖、构建输出和 Git 数据。 */
    String calculateSourceHash(Path projectDirectory);

    /** 生成会话关闭后固定源码并核对摘要，返回供构建和后续生成读取的版本引用。 */
    String freezeSource(VueGenerationTaskClaim claim, String expectedHash);
}
