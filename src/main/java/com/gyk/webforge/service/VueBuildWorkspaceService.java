package com.gyk.webforge.service;

import com.gyk.webforge.model.dto.vuetask.VueBuildTaskClaim;

import java.nio.file.Path;

/** 构建副本和发布产物的文件访问，所有路径由后端任务信息确定。 */
public interface VueBuildWorkspaceService {

    /** 核验固定源码并复制到本次构建尝试的全新目录，拒绝复用已有构建现场。 */
    Path prepareBuildWorkspace(VueBuildTaskClaim claim);

    /** 检查 dist/index.html 并原子发布完整产物，返回存储根目录内的相对引用。 */
    String publishDist(VueBuildTaskClaim claim, Path buildProject);

    /** 核验应用归属与 READY 状态，只返回该任务已发布目录内的普通文件。 */
    Path resolvePreviewFile(long taskId, long userId, String relativePath);
}
