package com.gyk.webforge.service.impl;

import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueBuildTaskClaim;
import com.gyk.webforge.model.entity.App;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VueSharedArtifactsTest {
    @TempDir Path root;
    private Path mount;
    private Path project;
    private VueVersionFiles local;
    private VueSharedArtifacts shared;

    @BeforeEach
    void setUp() throws Exception {
        mount = Files.createDirectory(root.resolve("artifacts"));
        local = new VueVersionFiles(Files.createDirectory(root.resolve("writer")));
        project = Files.createDirectory(local.root.resolve("project"));
        Files.writeString(project.resolve("App.vue"), "版本一");
        shared = new VueSharedArtifacts(mount.toString());
    }

    @Test
    void concurrentSourcePublishersConvergeWithoutCopyingBuildOutputs() throws Exception {
        for (String name : List.of("dist", "packages/demo/node_modules", ".git")) {
            Files.writeString(Files.createDirectories(project.resolve(name)).resolve("ignored"), "ignored");
        }
        String hash = local.hash(project, true);
        var bothStaged = new CyclicBarrier(2);
        Callable<String> publish = () -> shared.publishSource(42, 13, 1, local, project, hash, () -> {
            try {
                bothStaged.await(10, TimeUnit.SECONDS);
            } catch (Exception error) {
                throw new AssertionError(error);
            }
        });
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(publish);
            var second = pool.submit(publish);
            String ref = first.get(15, TimeUnit.SECONDS);
            assertEquals(ref, second.get(15, TimeUnit.SECONDS));
            Path frozen = mount.resolve(ref);
            assertEquals(hash, frozen.getFileName().toString());
            assertEquals("版本一", Files.readString(frozen.resolve("App.vue")));
            assertFalse(Files.exists(frozen.resolve("packages/demo/node_modules")));
            assertFalse(Files.exists(frozen.resolve("dist")));
            assertFalse(Files.exists(frozen.resolve(".git")));
            try (var siblings = Files.list(frozen.getParent())) {
                assertEquals(List.of(frozen), siblings.toList());
            }
        }
    }

    @Test
    void failedClaimDoesNotPublishOrLeakStagingFiles() throws Exception {
        var hash = local.hash(project, true);
        assertThrows(BusinessException.class, () -> shared.publishSource(42, 13, 1, local, project, hash,
                () -> { throw new BusinessException(ErrorCode.OPERATION_ERROR, "尝试已失效"); }));
        try (var entries = Files.list(mount.resolve("shared-v1/42/13/source-1"))) {
            assertEquals(0, entries.count());
        }
    }

    @Test
    void republishingDoesNotOverwriteAnExistingCorruptSourceVersion() throws Exception {
        String hash = local.hash(project, true);
        String ref = shared.publishSource(42, 13, 1, local, project, hash, () -> {});
        Path frozen = mount.resolve(ref);
        Files.writeString(frozen.resolve("App.vue"), "corrupted stored bytes");

        BusinessException error = assertThrows(BusinessException.class,
                () -> shared.publishSource(42, 13, 1, local, project, hash, () -> {}));

        assertEquals(ErrorCode.OPERATION_ERROR.getCode(), error.getCode());
        assertEquals("corrupted stored bytes", Files.readString(frozen.resolve("App.vue")));
        try (var entries = Files.list(frozen.getParent())) {
            assertEquals(List.of(frozen), entries.toList(), "失败的重复发布不能泄漏临时目录或覆盖已有版本");
        }
    }

    @Test
    void corruptOrForeignSourceIsRejectedBeforeBuildWorkspaceBecomesVisible() throws Exception {
        String ref = shared.publishSource(42, 13, 1, local, project, local.hash(project, true), () -> {});
        Files.writeString(mount.resolve(ref).resolve("App.vue"), "changed");
        var mapper = mock(VueGenerationTaskMapper.class);
        var deadline = LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5);
        Path reader = root.resolve("builder");
        var builds = new VueBuildWorkspaceServiceImpl(mapper, new VueTaskWorkspaceServiceImpl(mapper,
                reader.toString(), shared), reader.toString(), shared);
        for (String invalid : List.of(ref, ref.replace("/13/", "/14/"), ref.replace("source-1", "dist-2"))) {
            var claim = new VueBuildTaskClaim(13, 2, 42, invalid, deadline);
            when(mapper.selectLiveBuildClaim(13L)).thenReturn(claim);
            assertThrows(BusinessException.class, () -> builds.prepareBuildWorkspace(claim));
            try (var attempts = Files.list(reader.resolve("42/13"))) {
                assertEquals(0, attempts.count());
            }
        }
    }

    @Test
    void previewUsesOnlyTheCommittedDistAndReportsMissingMountAfterAuthorization() throws Exception {
        var dist = Files.createDirectory(project.resolve("dist"));
        Files.writeString(dist.resolve("index.html"), "one");
        Files.writeString(Files.createDirectory(dist.resolve("dist")).resolve("asset.js"), "nested");
        String first = shared.publishDist(42, 13, 2, local, dist, () -> {});
        Files.writeString(dist.resolve("index.html"), "two");
        String second = shared.publishDist(42, 13, 2, local, dist, () -> {});
        assertNotEquals(first, second);
        var mapper = mock(VueGenerationTaskMapper.class);
        var task = VueGenerationTask.builder().id(13L).appId(42L).attemptNo(2L).distRef(first)
                .status(VueGenerationTaskStatus.BUILDING).build();
        when(mapper.selectOneById(13L)).thenReturn(task);
        when(mapper.selectAppById(42L)).thenReturn(App.builder().id(42L).userId(7L).codeGenType("vue_project").build());
        String reader = root.resolve("preview").toString();
        var sources = new VueTaskWorkspaceServiceImpl(mapper, reader, shared);
        var builds = new VueBuildWorkspaceServiceImpl(mapper, sources, reader, shared);
        assertEquals(ErrorCode.NOT_FOUND_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> builds.resolvePreviewFile(13, 7, "")).getCode());
        task.setStatus(VueGenerationTaskStatus.READY);
        assertEquals("one", Files.readString(builds.resolvePreviewFile(13, 7, "")));
        assertEquals("nested", Files.readString(builds.resolvePreviewFile(13, 7, "dist/asset.js")));
        task.setDistRef(first.replace("dist-2", "dist-3"));
        assertEquals(ErrorCode.NOT_FOUND_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> builds.resolvePreviewFile(13, 7, "")).getCode());
        task.setDistRef(second);
        assertEquals("two", Files.readString(builds.resolvePreviewFile(13, 7, "")));
        var absent = root.resolve("unmounted");
        var offline = new VueBuildWorkspaceServiceImpl(mapper, sources, reader, new VueSharedArtifacts(absent.toString()));
        assertEquals(ErrorCode.NO_AUTH_ERROR.getCode(), assertThrows(BusinessException.class,
                () -> offline.resolvePreviewFile(13, 8, "")).getCode());
        assertEquals(ErrorCode.ARTIFACT_STORE_UNAVAILABLE.getCode(), assertThrows(BusinessException.class,
                () -> offline.resolvePreviewFile(13, 7, "")).getCode());
        assertFalse(Files.exists(absent));
    }
}
