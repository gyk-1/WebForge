package com.gyk.webforge.service.impl;

import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueBuildTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;
import com.gyk.webforge.model.entity.App;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskBaseKind;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实临时目录验证源码、构建副本、发布产物和预览访问的边界。 */
class VueBuildWorkspaceServiceTest {

    @TempDir
    Path root;
    private VueGenerationTaskMapper mapper;
    private VueGenerationTask task;
    private VueTaskWorkspaceServiceImpl sources;
    private VueBuildWorkspaceServiceImpl builds;
    private Path source;
    private App app;

    /** 固定一份真实源码后，将内存任务推进到已领取构建状态。 */
    @BeforeEach
    void setUp() throws Exception {
        mapper = mock(VueGenerationTaskMapper.class);
        sources = new VueTaskWorkspaceServiceImpl(mapper, root.toString());
        builds = new VueBuildWorkspaceServiceImpl(mapper, sources, root.toString());
        task = VueGenerationTask.builder().id(13L).appId(42L).userId(7L).attemptNo(1L)
                .status(VueGenerationTaskStatus.GENERATING).baseKind(VueGenerationTaskBaseKind.EMPTY)
                .deadlineAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5)).build();
        when(mapper.selectOneById(13L)).thenReturn(task);
        when(mapper.selectLiveBuildClaim(13L)).thenAnswer(invocation -> claim());
        VueGenerationTaskClaim generation = new VueGenerationTaskClaim(13, 1, 42, 7, "作品集",
                VueGenerationTaskBaseKind.EMPTY, null, task.getDeadlineAt());
        source = sources.prepareWorkspace(generation);
        Files.writeString(source.resolve("package.json"), "{}");
        Files.writeString(source.resolve("App.vue"), "固定源码");
        task.setSourceRef(sources.freezeSource(generation, sources.calculateSourceHash(source)));
        task.setStatus(VueGenerationTaskStatus.BUILDING);
        task.setAttemptNo(2L);
        app = App.builder().id(42L).userId(7L).codeGenType("vue_project").build();
        when(mapper.selectAppById(42L)).thenReturn(app);
    }

    /** 构建副本排除依赖和输出，修改副本不会污染固定源码，重复准备同一次尝试被拒绝。 */
    @Test
    void buildCopyIsIndependentAndDoesNotReuseExistingAttempt() throws Exception {
        Files.createDirectories(source.resolve("node_modules"));
        Files.writeString(source.resolve("node_modules/ignored.js"), "dependency");
        Files.createDirectories(source.resolve("dist"));
        Files.writeString(source.resolve("dist/index.html"), "stale output");
        Path project = builds.prepareBuildWorkspace(claim());
        assertEquals(root.resolve("42/13/build-2/project"), project);
        assertFalse(Files.exists(project.resolve("node_modules")));
        assertFalse(Files.exists(project.resolve("dist")));
        Files.writeString(project.resolve("App.vue"), "构建产生的修改");
        assertEquals("固定源码", Files.readString(source.resolve("App.vue")));
        assertThrows(BusinessException.class, () -> builds.prepareBuildWorkspace(claim()));
    }

    @Test
    void enablingSharedStoragePreservesLocalSourceAndPreviouslyPublishedPreview() throws Exception {
        Path legacyProject = builds.prepareBuildWorkspace(claim());
        writeDist(legacyProject);
        task.setDistRef(builds.publishDist(claim(), legacyProject));
        task.setStatus(VueGenerationTaskStatus.READY);
        var shared = new VueSharedArtifacts(Files.createDirectory(root.resolve("artifacts")).toString());
        var reader = new VueBuildWorkspaceServiceImpl(mapper, sources, root.toString(), shared);
        assertEquals("<html>版本 13</html>", Files.readString(reader.resolvePreviewFile(13, 7, "")));
        task.setAttemptNo(3L);
        task.setStatus(VueGenerationTaskStatus.BUILDING);
        Path migrated = reader.prepareBuildWorkspace(claim());
        assertEquals("固定源码", Files.readString(migrated.resolve("App.vue")));
        writeDist(migrated);
        assertTrue(reader.publishDist(claim(), migrated).startsWith("shared-v1/42/13/dist-3/"));
    }

    /** 固定后内容发生变化时拒绝构建，不创建可执行副本。 */
    @Test
    void changedFrozenSourceIsRejected() throws Exception {
        Files.writeString(source.resolve("App.vue"), "固定后遭修改");
        assertThrows(BusinessException.class, () -> builds.prepareBuildWorkspace(claim()));
        assertFalse(Files.exists(root.resolve("42/13/build-2")));
    }

    /** 不能用其他任务源码或越界引用作为本任务输入。 */
    @Test
    void foreignAndOutsideSourceReferencesAreRejected() {
        task.setSourceRef("42/99/generation-1/project");
        assertThrows(BusinessException.class, () -> builds.prepareBuildWorkspace(claim()));
        task.setSourceRef("../outside");
        assertThrows(BusinessException.class, () -> builds.prepareBuildWorkspace(claim()));
    }

    /** dist 在完整复制后保存，READY 前不可读取，发布后构建现场修改不影响产物。 */
    @Test
    void publishedDistIsIndependentAndOnlyServedAfterReady() throws Exception {
        Path project = builds.prepareBuildWorkspace(claim());
        writeDist(project);
        String reference = builds.publishDist(claim(), project);
        assertEquals("42/13/published-2", reference);
        task.setDistRef(reference);
        assertThrows(BusinessException.class, () -> builds.resolvePreviewFile(13, 7, ""));
        task.setStatus(VueGenerationTaskStatus.READY);
        task.setDeadlineAt(null);
        assertEquals("<html>版本 13</html>", Files.readString(builds.resolvePreviewFile(13, 7, "")));
        Files.writeString(project.resolve("dist/index.html"), "后续构建现场变化");
        assertEquals("<html>版本 13</html>", Files.readString(builds.resolvePreviewFile(13, 7, "index.html")));
        assertEquals("console.log('13')", Files.readString(builds.resolvePreviewFile(13, 7, "assets/main.js")));
        assertFalse(Files.exists(root.resolve(reference).resolve("package.json")));
    }

    /** 缺少入口、目录参数不匹配和过期尝试都不能保存为发布产物。 */
    @Test
    void incompleteOrStaleBuildCannotPublish() throws Exception {
        Path project = builds.prepareBuildWorkspace(claim());
        Files.createDirectories(project.resolve("dist"));
        assertThrows(BusinessException.class, () -> builds.publishDist(claim(), project));
        writeDist(project);
        assertThrows(BusinessException.class, () -> builds.publishDist(claim(), source));
        VueBuildTaskClaim old = claim();
        task.setAttemptNo(3L);
        assertThrows(BusinessException.class, () -> builds.publishDist(old, project));
        assertFalse(Files.exists(root.resolve("42/13/published-2")));
    }

    /** 文件权限按当前应用归属核验，路径不能跳出发布目录，源码与依赖不可通过该路由访问。 */
    @Test
    void previewEnforcesOwnershipAndPathBoundaries() throws Exception {
        Path project = builds.prepareBuildWorkspace(claim());
        writeDist(project);
        task.setDistRef(builds.publishDist(claim(), project));
        task.setStatus(VueGenerationTaskStatus.READY);
        task.setDeadlineAt(null);
        assertEquals(ErrorCode.NO_AUTH_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> builds.resolvePreviewFile(13, 8, "index.html")).getCode());
        for (String path : new String[]{"../generation-1/project/package.json", "assets/../../App.vue", "D:/secret", "/index.html", "package.json"}) {
            assertEquals(ErrorCode.NOT_FOUND_ERROR.getCode(), assertThrows(BusinessException.class,
                    () -> builds.resolvePreviewFile(13, 7, path)).getCode());
        }
        task.setDistRef("42/99/published-2");
        assertThrows(BusinessException.class, () -> builds.resolvePreviewFile(13, 7, "index.html"));
    }

    /** 第二次构建使用全新目录，固定源码引用始终保持相同。 */
    @Test
    void retryUsesNewAttemptDirectoryWithoutOldOutputs() throws Exception {
        Path first = builds.prepareBuildWorkspace(claim());
        writeDist(first);
        task.setAttemptNo(3L);
        Path second = builds.prepareBuildWorkspace(claim());
        assertEquals(root.resolve("42/13/build-3/project"), second);
        assertFalse(Files.exists(second.resolve("dist")));
        assertEquals("固定源码", Files.readString(second.resolve("App.vue")));
        assertEquals("固定源码", Files.readString(source.resolve("App.vue")));
    }

    /** 发布目录已经存在时拒绝覆盖，保留第一次保存的完整版本。 */
    @Test
    void existingPublishedDirectoryCannotBeOverwritten() throws Exception {
        Path project = builds.prepareBuildWorkspace(claim());
        writeDist(project);
        String reference = builds.publishDist(claim(), project);
        Files.writeString(project.resolve("dist/index.html"), "试图覆盖");
        assertThrows(BusinessException.class, () -> builds.publishDist(claim(), project));
        assertEquals("<html>版本 13</html>", Files.readString(root.resolve(reference).resolve("index.html")));
    }

    /** 为当前任务生成不可变的构建领取凭证。 */
    private VueBuildTaskClaim claim() {
        return new VueBuildTaskClaim(13, task.getAttemptNo(), 42, task.getSourceRef(), task.getDeadlineAt());
    }

    /** 创建最小静态产物，用于文件复制与发布校验。 */
    private void writeDist(Path project) throws Exception {
        Path dist = Files.createDirectories(project.resolve("dist/assets"));
        Files.writeString(dist.getParent().resolve("index.html"), "<html>版本 13</html>");
        Files.writeString(dist.resolve("main.js"), "console.log('13')");
    }
}
