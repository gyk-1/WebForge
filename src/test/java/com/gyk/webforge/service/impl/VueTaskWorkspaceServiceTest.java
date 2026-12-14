package com.gyk.webforge.service.impl;

import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskBaseKind;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class VueTaskWorkspaceServiceTest {

    @TempDir
    Path temporaryRoot;

    private Path storage;
    private VueGenerationTaskMapper mapper;
    private VueGenerationTask task;
    private VueTaskWorkspaceServiceImpl service;

    /** 每个测试使用独立临时存储，模拟已经领取的生成任务。 */
    @BeforeEach
    void setUp() {
        storage = temporaryRoot.resolve("storage");
        mapper = mock(VueGenerationTaskMapper.class);
        task = VueGenerationTask.builder()
                .id(13L).appId(42L).userId(7L).attemptNo(1L)
                .status(VueGenerationTaskStatus.GENERATING)
                .baseKind(VueGenerationTaskBaseKind.EMPTY)
                .deadlineAt(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(5))
                .build();
        when(mapper.selectOneById(13L)).thenReturn(task);
        service = new VueTaskWorkspaceServiceImpl(mapper, storage.toString());
    }

    /** 首次生成得到空源码目录，准备标记存放在其父目录。 */
    @Test
    void emptyTaskGetsAnEmptyProjectDirectory() throws IOException {
        Path project = service.prepareWorkspace(claim());
        assertEquals(storage.resolve("42/13/generation-1/project"), project);
        assertTrue(Files.isDirectory(project));
        assertTrue(Files.isRegularFile(project.getParent().resolve(".prepared")));
        try (var children = Files.list(project)) {
            assertEquals(0, children.count());
        }
    }

    /** 从冻结源码复制可编辑副本，跳过依赖、产物和 Git 数据。 */
    @Test
    void copiesFrozenSourceAndPreservesBaseVersion() throws IOException {
        Path source = baseSource();
        for (String directory : List.of("node_modules", "dist", ".git")) {
            Path excluded = Files.createDirectories(source.resolve(directory));
            Files.writeString(excluded.resolve("ignored.txt"), "ignored");
        }
        Files.writeString(source.resolve("package.json"), "{}");
        Path project = service.prepareWorkspace(claim());
        assertEquals("<template>原版</template>", Files.readString(project.resolve("src/App.vue")));
        assertEquals("{}", Files.readString(project.resolve("package.json")));
        for (String directory : List.of("node_modules", "dist", ".git")) {
            assertFalse(Files.exists(project.resolve(directory)));
        }
        Files.writeString(project.resolve("src/App.vue"), "<template>修改版</template>");
        assertEquals("<template>原版</template>", Files.readString(source.resolve("src/App.vue")));
    }

    /** 再次准备同一任务时保留已有修改，其他任务的源码目录互相隔离。 */
    @Test
    void repeatedPreparationPreservesEditsAndSeparatesTasks() throws IOException {
        baseSource();
        VueGenerationTaskClaim firstClaim = claim();
        Path first = service.prepareWorkspace(firstClaim);
        Files.writeString(first.resolve("src/App.vue"), "保留本轮修改");
        assertEquals(first, service.prepareWorkspace(firstClaim));
        assertEquals("保留本轮修改", Files.readString(first.resolve("src/App.vue")));

        VueGenerationTask other = VueGenerationTask.builder()
                .id(14L).appId(42L).userId(7L).attemptNo(1L)
                .status(VueGenerationTaskStatus.GENERATING).baseKind(VueGenerationTaskBaseKind.TASK)
                .baseTaskId(12L).deadlineAt(task.getDeadlineAt()).build();
        when(mapper.selectOneById(14L)).thenReturn(other);
        Path second = service.prepareWorkspace(new VueGenerationTaskClaim(
                14, 1, 42, 7, "修改", VueGenerationTaskBaseKind.TASK, 12L, task.getDeadlineAt()));
        assertFalse(first.equals(second));
        assertEquals("<template>原版</template>", Files.readString(second.resolve("src/App.vue")));
    }

    /** 两个调用同时准备同一目录，完整发布后复用相同源码。 */
    @Test
    void concurrentPreparationPublishesOneCompleteWorkspace() throws Exception {
        baseSource();
        VueGenerationTaskClaim claim = claim();
        CyclicBarrier start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var left = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return service.prepareWorkspace(claim);
            });
            var right = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return service.prepareWorkspace(claim);
            });
            Path first = left.get(10, TimeUnit.SECONDS);
            assertEquals(first, right.get(10, TimeUnit.SECONDS));
            assertEquals("<template>原版</template>", Files.readString(first.resolve("src/App.vue")));
        }
        try (var attempts = Files.list(storage.resolve("42/13"))) {
            assertEquals(1, attempts.count());
        }
    }

    /** 基准文件丢失或属于其他应用时拒绝准备，清理本次临时目录。 */
    @Test
    void rejectsMissingAndForeignBaseSource() throws IOException {
        Path source = baseSource();
        VueGenerationTask base = mapper.selectOneById(12L);
        base.setSourceRef("sources/missing");
        assertOperationFailure();
        base.setSourceRef(storage.relativize(source).toString());
        base.setAppId(99L);
        assertOperationFailure();
        assertFalse(Files.exists(storage.resolve("42/13/generation-1")));
        try (var attempts = Files.list(storage.resolve("42/13"))) {
            assertEquals(0, attempts.count());
        }
    }

    /** 越出存储根目录的引用和包含目标的源码目录均被拒绝。 */
    @Test
    void rejectsOutsideAndRecursiveSourcePaths() throws IOException {
        baseSource();
        VueGenerationTask base = mapper.selectOneById(12L);
        Files.createDirectories(temporaryRoot.resolve("outside"));
        base.setSourceRef("../outside");
        assertOperationFailure();
        base.setSourceRef(".");
        assertOperationFailure();
        assertFalse(Files.exists(storage.resolve("42/13/generation-1")));
    }

    /** 复制期间任务失效时丢弃临时结果，不发布已经准备的文件。 */
    @Test
    void taskEndingDuringPreparationLeavesNoPublishedWorkspace() throws IOException {
        baseSource();
        VueGenerationTask ended = new VueGenerationTask();
        ended.setStatus(VueGenerationTaskStatus.GEN_FAILED);
        when(mapper.selectOneById(13L)).thenReturn(task, ended);
        assertOperationFailure();
        assertFalse(Files.exists(storage.resolve("42/13/generation-1")));
        try (var attempts = Files.list(storage.resolve("42/13"))) {
            assertEquals(0, attempts.count());
        }
    }

    /** 既有目录缺少完整标记时保留现场，避免覆盖其中的文件。 */
    @Test
    void refusesIncompleteExistingWorkspaceAndExpiredClaim() throws IOException {
        Path existing = Files.createDirectories(storage.resolve("42/13/generation-1/project"));
        Files.writeString(existing.resolve("keep.txt"), "保留");
        assertOperationFailure();
        assertEquals("保留", Files.readString(existing.resolve("keep.txt")));
        task.setDeadlineAt(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        assertOperationFailure();
    }

    /** 创建顺序、绝对存储位置和时间戳不同，不会改变相同源码的摘要。 */
    @Test
    void sourceHashIsStableAcrossCreationOrderAndTimestamps() throws IOException {
        Path first = service.prepareWorkspace(claim());
        Path second = Files.createDirectories(storage.resolve("other/project"));
        Files.writeString(first.resolve("b.js"), "second");
        Files.writeString(first.resolve("a.vue"), "first");
        Files.writeString(second.resolve("a.vue"), "first");
        Files.writeString(second.resolve("b.js"), "second");
        Files.setLastModifiedTime(second.resolve("a.vue"), FileTime.fromMillis(1));
        assertEquals(service.calculateSourceHash(first), service.calculateSourceHash(second));
    }

    /** 写回相同内容不变；修改、重命名、新增与删除都会反映到内容摘要。 */
    @Test
    void sourceHashDetectsRealFileChanges() throws IOException {
        Path project = service.prepareWorkspace(claim());
        Files.writeString(project.resolve("App.vue"), "原内容");
        String original = service.calculateSourceHash(project);
        Files.writeString(project.resolve("App.vue"), "原内容");
        assertEquals(original, service.calculateSourceHash(project));
        Files.writeString(project.resolve("App.vue"), "新内容");
        assertNotEquals(original, service.calculateSourceHash(project));
        Files.writeString(project.resolve("App.vue"), "原内容");
        Files.move(project.resolve("App.vue"), project.resolve("renamed.vue"));
        assertNotEquals(original, service.calculateSourceHash(project));
        Files.move(project.resolve("renamed.vue"), project.resolve("App.vue"));
        Files.writeString(project.resolve("extra.js"), "new");
        assertNotEquals(original, service.calculateSourceHash(project));
        Files.delete(project.resolve("extra.js"));
        assertEquals(original, service.calculateSourceHash(project));
        Files.delete(project.resolve("App.vue"));
        assertNotEquals(original, service.calculateSourceHash(project));
    }

    /** 依赖和构建输出不参与比较，根目录外的路径不能计算为本项目源码。 */
    @Test
    void sourceHashExcludesGeneratedDirectoriesAndRejectsOutsideRoot() throws IOException {
        Path project = service.prepareWorkspace(claim());
        String original = service.calculateSourceHash(project);
        for (String directory : List.of("node_modules", "dist", ".git")) {
            Path excluded = Files.createDirectories(project.resolve(directory));
            Files.writeString(excluded.resolve("ignored.js"), "ignored");
        }
        assertEquals(original, service.calculateSourceHash(project));
        assertThrows(BusinessException.class, () -> service.calculateSourceHash(temporaryRoot));
    }

    /** 固定源码直接引用原目录，重复固定可复用，固定后不能重新准备成可编辑目录。 */
    @Test
    void freezesOriginalWorkspaceWithoutCopyingSource() throws IOException {
        Path project = service.prepareWorkspace(claim());
        Files.writeString(project.resolve("App.vue"), "作品集");
        String hash = service.calculateSourceHash(project);
        String reference = service.freezeSource(claim(), hash);
        assertEquals("42/13/generation-1/project", reference);
        assertEquals(project, storage.resolve(reference));
        assertEquals(hash, Files.readString(project.getParent().resolve(".frozen")));
        assertEquals(reference, service.freezeSource(claim(), hash));
        assertEquals(hash, service.calculateSourceHash(project));
        assertThrows(BusinessException.class, () -> service.prepareWorkspace(claim()));
        try (var children = Files.list(project.getParent())) {
            assertEquals(3, children.count(), "只有 project、准备标记和固定标记，不额外复制源码");
        }
    }

    /** 摘要不匹配或任务过期时不产生固定标记，也不修改原有源码。 */
    @Test
    void refusesChangedOrExpiredSourceBeforeFreezing() throws IOException {
        Path project = service.prepareWorkspace(claim());
        String before = service.calculateSourceHash(project);
        Files.writeString(project.resolve("App.vue"), "修改后");
        assertThrows(BusinessException.class, () -> service.freezeSource(claim(), before));
        assertFalse(Files.exists(project.getParent().resolve(".frozen")));
        String current = service.calculateSourceHash(project);
        task.setDeadlineAt(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        assertThrows(BusinessException.class, () -> service.freezeSource(claim(), current));
        assertFalse(Files.exists(project.getParent().resolve(".frozen")));
        assertEquals("修改后", Files.readString(project.resolve("App.vue")));
    }

    /** 创建同应用成功版本的源码，并将当前任务设为从该版本开始。 */
    private Path baseSource() throws IOException {
        Path source = Files.createDirectories(storage.resolve("sources/12"));
        Files.createDirectories(source.resolve("src"));
        Files.writeString(source.resolve("src/App.vue"), "<template>原版</template>");
        VueGenerationTask base = VueGenerationTask.builder()
                .id(12L).appId(42L).status(VueGenerationTaskStatus.READY)
                .sourceRef("sources/12").build();
        when(mapper.selectOneById(12L)).thenReturn(base);
        task.setBaseKind(VueGenerationTaskBaseKind.TASK);
        task.setBaseTaskId(12L);
        return source;
    }

    /** 根据当前测试任务生成对应的领取凭证。 */
    private VueGenerationTaskClaim claim() {
        return new VueGenerationTaskClaim(task.getId(), task.getAttemptNo(), task.getAppId(), task.getUserId(),
                "修改", task.getBaseKind(), task.getBaseTaskId(), task.getDeadlineAt());
    }

    /** 统一断言任务或文件状态不满足准备条件时的业务错误。 */
    private void assertOperationFailure() {
        BusinessException exception = assertThrows(BusinessException.class, () -> service.prepareWorkspace(claim()));
        assertEquals(ErrorCode.OPERATION_ERROR.getCode(), exception.getCode());
    }
}
