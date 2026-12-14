package com.gyk.webforge.service.impl;

import com.gyk.webforge.constant.AppConstant;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.exception.ThrowUtils;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueBuildTaskClaim;
import com.gyk.webforge.model.entity.App;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.CodeGenTypeEnum;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.service.VueBuildWorkspaceService;
import com.gyk.webforge.service.VueTaskWorkspaceService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;

/** 构建目录与发布目录按任务及尝试号隔离，只有数据库引用的 READY 产物可访问。 */
@Service
public class VueBuildWorkspaceServiceImpl implements VueBuildWorkspaceService {

    private final VueGenerationTaskMapper taskMapper;
    private final VueTaskWorkspaceService sourceWorkspace;
    private final Path workspaceRoot;
    private final VueVersionFiles local;
    private final VueSharedArtifacts shared;

    public VueBuildWorkspaceServiceImpl(VueGenerationTaskMapper taskMapper, VueTaskWorkspaceService sourceWorkspace,
                                        String workspaceRoot) {
        this(taskMapper, sourceWorkspace, workspaceRoot, new VueSharedArtifacts(""));
    }

    /** 与生成目录使用同一存储配置，复用源码摘要算法验证固定版本。 */
    @Autowired
    public VueBuildWorkspaceServiceImpl(VueGenerationTaskMapper taskMapper, VueTaskWorkspaceService sourceWorkspace,
                                         @Value("${web-forge.vue-task.workspace-root:${user.dir}/tmp/vue_tasks}") String workspaceRoot,
                                         VueSharedArtifacts shared) {
        this.taskMapper = taskMapper;
        this.sourceWorkspace = sourceWorkspace;
        this.local = new VueVersionFiles(Path.of(workspaceRoot));
        this.workspaceRoot = local.root;
        this.shared = shared;
    }

    /** 核验领取凭证与固定标记，复制到临时目录后原子发布本次构建副本。 */
    @Override
    public Path prepareBuildWorkspace(VueBuildTaskClaim claim) {
        requireActiveClaim(claim);
        Path taskRoot = workspaceRoot.resolve(Long.toString(claim.appId())).resolve(Long.toString(claim.taskId()));
        Path attempt = taskRoot.resolve("build-" + claim.attemptNo());
        Path staging = null;
        try {
            Files.createDirectories(workspaceRoot);
            local.createParents(taskRoot);
            local.check(attempt);
            ThrowUtils.throwIf(Files.exists(attempt, LinkOption.NOFOLLOW_LINKS),
                    ErrorCode.OPERATION_ERROR, "本次构建目录已存在，拒绝重复运行");
            staging = Files.createTempDirectory(taskRoot, ".build-prepare-");
            Path project = Files.createDirectory(staging.resolve("project"));
            if (VueSharedArtifacts.isShared(claim.sourceRef())) {
                shared.restoreSource(claim.sourceRef(), claim.appId(), claim.taskId(), local, project);
            } else {
                restoreLegacySource(claim, taskRoot, project);
            }
            requireActiveClaim(claim);
            Files.move(staging, attempt, StandardCopyOption.ATOMIC_MOVE);
            return attempt.resolve("project");
        } catch (IOException error) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "准备 Vue 构建目录失败：" + error.getMessage());
        } finally {
            VueVersionFiles.discardStaging(staging);
        }
    }

    private void restoreLegacySource(VueBuildTaskClaim claim, Path taskRoot, Path project) throws IOException {
        Path source = workspaceRoot.resolve(claim.sourceRef()).normalize();
        local.directory(source);
        ThrowUtils.throwIf(!source.getFileName().toString().equals("project")
                        || !Objects.equals(source.getParent().getParent(), taskRoot)
                        || !source.getParent().getFileName().toString().matches("generation-[1-9][0-9]*"),
                ErrorCode.OPERATION_ERROR, "源码引用不属于当前任务");
        Path marker = source.getParent().resolve(AppConstant.VUE_TASK_FROZEN_MARKER);
        local.check(marker);
        ThrowUtils.throwIf(!Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS), ErrorCode.OPERATION_ERROR, "构建源码尚未固定");
        String expectedHash = Files.readString(marker, StandardCharsets.UTF_8);
        ThrowUtils.throwIf(!expectedHash.equals(sourceWorkspace.calculateSourceHash(source)),
                ErrorCode.OPERATION_ERROR, "固定源码内容已经改变");
        local.copy(source, project, true);
        ThrowUtils.throwIf(!expectedHash.equals(sourceWorkspace.calculateSourceHash(project)),
                ErrorCode.OPERATION_ERROR, "复制后的构建源码不完整");
    }

    /** 只接受本次构建目录中的完整 dist，临时复制完成后原子移动到独立发布目录。 */
    @Override
    public String publishDist(VueBuildTaskClaim claim, Path buildProject) {
        requireActiveClaim(claim);
        Path taskRoot = workspaceRoot.resolve(Long.toString(claim.appId())).resolve(Long.toString(claim.taskId()));
        Path expectedProject = taskRoot.resolve("build-" + claim.attemptNo()).resolve("project");
        ThrowUtils.throwIf(buildProject == null || !expectedProject.equals(buildProject.toAbsolutePath().normalize()),
                ErrorCode.OPERATION_ERROR, "构建目录不属于本次尝试");
        Path dist = expectedProject.resolve("dist");
        Path published = taskRoot.resolve("published-" + claim.attemptNo());
        Path staging = null;
        try {
            local.check(dist.resolve("index.html"));
            ThrowUtils.throwIf(!Files.isRegularFile(dist.resolve("index.html"), LinkOption.NOFOLLOW_LINKS),
                    ErrorCode.OPERATION_ERROR, "构建产物缺少 dist/index.html");
            if (shared.enabled()) {
                return shared.publishDist(claim.appId(), claim.taskId(), claim.attemptNo(), local, dist,
                        () -> requireActiveClaim(claim));
            }
            local.check(published);
            ThrowUtils.throwIf(Files.exists(published, LinkOption.NOFOLLOW_LINKS),
                    ErrorCode.OPERATION_ERROR, "本次产物已经保存，拒绝覆盖发布目录");
            staging = Files.createTempDirectory(taskRoot, ".publish-");
            local.copy(dist, staging, false);
            requireActiveClaim(claim);
            Files.move(staging, published, StandardCopyOption.ATOMIC_MOVE);
            return workspaceRoot.relativize(published).toString().replace('\\', '/');
        } catch (IOException error) {
            throw new BusinessException(ErrorCode.OPERATION_ERROR, "保存 Vue 构建产物失败：" + error.getMessage());
        } finally {
            VueVersionFiles.discardStaging(staging);
        }
    }

    /** 普通查询核验登录用户归属，只允许读取 READY 任务当前尝试的发布产物。 */
    @Override
    public Path resolvePreviewFile(long taskId, long userId, String relativePath) {
        ThrowUtils.throwIf(taskId <= 0 || userId <= 0, ErrorCode.PARAMS_ERROR, "任务或用户 ID 无效");
        VueGenerationTask task = taskMapper.selectOneById(taskId);
        ThrowUtils.throwIf(task == null, ErrorCode.NOT_FOUND_ERROR, "任务不存在");
        App app = taskMapper.selectAppById(task.getAppId());
        ThrowUtils.throwIf(app == null, ErrorCode.NOT_FOUND_ERROR, "应用不存在");
        ThrowUtils.throwIf(!Objects.equals(app.getUserId(), userId), ErrorCode.NO_AUTH_ERROR);
        ThrowUtils.throwIf(!CodeGenTypeEnum.VUE_PROJECT.getValue().equals(app.getCodeGenType())
                        || task.getStatus() != VueGenerationTaskStatus.READY || task.getDistRef() == null,
                ErrorCode.NOT_FOUND_ERROR, "任务尚无可用预览");
        try {
            if (VueSharedArtifacts.isShared(task.getDistRef())) {
                return shared.previewFile(task.getDistRef(), task.getAppId(), taskId, task.getAttemptNo(), relativePath);
            }
            Path published = workspaceRoot.resolve(task.getDistRef()).normalize();
            Path expected = workspaceRoot.resolve(Long.toString(task.getAppId())).resolve(Long.toString(taskId))
                    .resolve("published-" + task.getAttemptNo());
            ThrowUtils.throwIf(!published.equals(expected), ErrorCode.NOT_FOUND_ERROR, "预览引用无效");
            return local.previewFile(published, relativePath);
        } catch (BusinessException error) {
            if (error.getCode() == ErrorCode.ARTIFACT_STORE_UNAVAILABLE.getCode()) throw error;
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "预览文件不可用");
        } catch (IOException | java.nio.file.InvalidPathException error) {
            throw new BusinessException(ErrorCode.NOT_FOUND_ERROR, "预览文件不可用");
        }
    }

    /** 在复制和发布前后核对数据库状态、尝试号、源码引用和 UTC 截止时间。 */
    private void requireActiveClaim(VueBuildTaskClaim claim) {
        ThrowUtils.throwIf(claim == null || claim.taskId() <= 0 || claim.appId() <= 0 || claim.attemptNo() <= 0,
                ErrorCode.PARAMS_ERROR, "构建领取凭证无效");
        ThrowUtils.throwIf(!claim.equals(taskMapper.selectLiveBuildClaim(claim.taskId())),
                ErrorCode.OPERATION_ERROR, "构建任务已失效或领取凭证不匹配");
    }

}
