package com.gyk.webforge.service;

import cn.hutool.json.JSONUtil;
import com.gyk.webforge.controller.VueTaskPreviewController;
import com.gyk.webforge.core.builder.VueProjectBuilder;
import com.gyk.webforge.core.coordinator.VueBuildCoordinator;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskSubmitRequest;
import com.gyk.webforge.model.entity.User;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.service.impl.VueBuildWorkspaceServiceImpl;
import com.gyk.webforge.service.impl.VueGenerationTaskServiceImpl;
import com.gyk.webforge.service.impl.VueTaskWorkspaceServiceImpl;
import com.gyk.webforge.service.impl.VueSharedArtifacts;
import com.mybatisflex.spring.FlexSqlSessionFactoryBean;
import com.mybatisflex.spring.FlexTransactionManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import com.gyk.webforge.support.VueTaskTestSchema;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 在独立本地 MySQL 中验证构建状态、尝试隔离、发布与预览；真实 Vue 构建可显式开启。 */
@EnabledIfEnvironmentVariable(named = "VUE_TASK_TEST_MYSQL_URL",
        matches = "jdbc:mysql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/web_forge_vue_task_test_[a-f0-9]+(?:\\?.*)?")
@org.junit.jupiter.api.Tag("external-service")
class VueBuildCoordinatorIntegrationTest {

    @TempDir
    Path temporaryRoot;
    private static JdbcTemplate jdbc;
    private static VueGenerationTaskMapper mapper;
    private static FlexTransactionManager transactions;
    private Path storage;
    private VueGenerationTaskService tasks;
    private VueTaskWorkspaceService sources;
    private VueBuildWorkspaceServiceImpl workspace;
    private VueProjectBuilder builder;
    private VueBuildCoordinator coordinator;

    /** 仅在测试环境显式指定的本地临时库中创建最小表结构。 */
    @BeforeAll
    static void setUpDatabase() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(System.getenv("VUE_TASK_TEST_MYSQL_URL"),
                System.getenv("VUE_TASK_TEST_MYSQL_USER"), System.getenv("VUE_TASK_TEST_MYSQL_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS app (
                    id BIGINT PRIMARY KEY, userId BIGINT NOT NULL,
                    codeGenType VARCHAR(64) NOT NULL, isDelete TINYINT NOT NULL DEFAULT 0
                ) ENGINE=InnoDB
                """);
        VueTaskTestSchema.initialize(dataSource);
        FlexSqlSessionFactoryBean factory = new FlexSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new ClassPathResource("mapper/VueGenerationTaskMapper.xml"));
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(VueGenerationTaskMapper.class);
        transactions = new FlexTransactionManager();
    }

    /** 使用真实任务服务和文件服务，默认仅替换耗时的 npm 命令。 */
    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM vue_generation_task");
        jdbc.update("DELETE FROM app");
        jdbc.update("INSERT INTO app (id, userId, codeGenType) VALUES (42, 7, 'vue_project')");
        storage = temporaryRoot.resolve("storage");
        tasks = spy(new VueGenerationTaskServiceImpl(mapper, transactions, 128, 120, new SimpleMeterRegistry()));
        sources = new VueTaskWorkspaceServiceImpl(mapper, storage.toString());
        workspace = spy(new VueBuildWorkspaceServiceImpl(mapper, sources, storage.toString()));
        builder = mock(VueProjectBuilder.class);
        coordinator = coordinator(builder);
    }

    /** 成功构建后保存 READY 和独立产物；原始固定源码不变，重复消费不重复构建。 */
    @Test
    void successfulBuildPublishesPreviewAndDoesNotModifySource() throws Exception {
        long id = queueBuild("ready", false);
        Path source = fixedSource(id);
        String sourceHash = sources.calculateSourceHash(source);
        successfulBuilder();
        coordinator.execute(id);
        VueGenerationTask task = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.READY, task.getStatus());
        assertEquals(2L, task.getAttemptNo());
        assertEquals(sourceHash, sources.calculateSourceHash(source));
        assertNull(task.getDeadlineAt());
        assertTrue(Files.isRegularFile(storage.resolve(task.getDistRef()).resolve("index.html")));
        assertEquals(id, tasks.getLatestTask(42, 7).orElseThrow().latestReadyTaskId());
        MockMvc mvc = previewMvc();
        mvc.perform(get("/vue-tasks/" + id + "/preview/")).andExpect(status().isOk()).andExpect(content().string("<html>版本预览</html>"));
        mvc.perform(get("/vue-tasks/" + id + "/preview/assets/main.js")).andExpect(status().isOk());
        mvc.perform(get("/vue-tasks/" + id + "/preview/assets/main.css")).andExpect(status().isOk());
        coordinator.execute(id);
        verify(builder).buildProject(anyString(), any());
    }

    /** 新任务构建失败时仍能访问旧 READY，失败任务的源码引用保留供重试。 */
    @Test
    void failedNewVersionKeepsPreviousReadyPreview() throws Exception {
        long old = queueBuild("old", false);
        successfulBuilder();
        coordinator.execute(old);
        long current = queueBuild("failed", false);
        String sourceRef = mapper.selectOneById(current).getSourceRef();
        doReturn(new VueProjectBuilder.BuildResult(false, "模拟编译错误")).when(builder).buildProject(anyString(), any());
        coordinator.execute(current);
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, mapper.selectOneById(current).getStatus());
        assertEquals(sourceRef, mapper.selectOneById(current).getSourceRef());
        assertEquals(old, tasks.getLatestTask(42, 7).orElseThrow().latestReadyTaskId());
        assertTrue(Files.exists(workspace.resolvePreviewFile(old, 7, "")));
        assertThrows(BusinessException.class, () -> workspace.resolvePreviewFile(current, 7, ""));
    }

    /** 失败后重试递增尝试号，使用相同源码与全新构建目录，最终可进入 READY。 */
    @Test
    void retryUsesSameSourceAndNewAttempt() throws Exception {
        long id = queueBuild("retry", false);
        String reference = mapper.selectOneById(id).getSourceRef();
        doReturn(new VueProjectBuilder.BuildResult(false, "第一次失败")).when(builder).buildProject(anyString(), any());
        coordinator.execute(id);
        assertTrue(tasks.retryBuild(id, 7));
        successfulBuilder();
        coordinator.execute(id);
        VueGenerationTask ready = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.READY, ready.getStatus());
        assertEquals(3L, ready.getAttemptNo());
        assertEquals(reference, ready.getSourceRef());
        assertTrue(Files.isDirectory(storage.resolve("42/" + id + "/build-2/project")));
        assertTrue(Files.isDirectory(storage.resolve("42/" + id + "/build-3/project")));
        assertTrue(ready.getDistRef().endsWith("published-3"));
    }

    /** 命令声称成功但没有 dist/index.html 时，不能提交 READY。 */
    @Test
    void successWithoutEntryFileIsBuildFailure() throws Exception {
        long id = queueBuild("missing-index", false);
        doReturn(new VueProjectBuilder.BuildResult(true, null)).when(builder).buildProject(anyString(), any());
        coordinator.execute(id);
        VueGenerationTask task = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, task.getStatus());
        assertTrue(task.getErrorSummary().contains("index.html"));
        assertNull(task.getDistRef());
    }

    /** 长编译日志保留末尾的真正错误，并符合数据库 1024 字符上限。 */
    @Test
    void longFailureOutputRetainsActualErrorAtTheEnd() throws Exception {
        long id = queueBuild("long-error", false);
        String output = "编译输出".repeat(500) + "最终编译错误：缺少组件";
        doReturn(new VueProjectBuilder.BuildResult(false, output)).when(builder).buildProject(anyString(), any());
        coordinator.execute(id);
        String summary = mapper.selectOneById(id).getErrorSummary();
        assertEquals(1024, summary.codePointCount(0, summary.length()));
        assertTrue(summary.endsWith("最终编译错误：缺少组件"));
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, mapper.selectOneById(id).getStatus());
    }

    /** 超时收尾先完成时，迟到的构建产物不能发布，也不覆盖原有超时错误。 */
    @Test
    void expiredBuildCannotPublishLateOutput() throws Exception {
        long id = queueBuild("timeout", false);
        doAnswer(invocation -> {
            writeDist(Path.of(invocation.getArgument(0, String.class)));
            expire(id);
            return new VueProjectBuilder.BuildResult(true, null);
        }).when(builder).buildProject(anyString(), any());
        coordinator.execute(id);
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, mapper.selectOneById(id).getStatus());
        assertEquals("BUILD_TIMEOUT", mapper.selectOneById(id).getErrorCode());
        assertNull(mapper.selectOneById(id).getDistRef());
        assertFalse(Files.exists(storage.resolve("42/" + id + "/published-2")));
    }

    /** 当前尝试号已变化时拒绝旧构建结果，原尝试不能写 READY 或 BUILD_FAILED。 */
    @Test
    void staleAttemptCannotCommitBuildResult() throws Exception {
        long id = queueBuild("stale", false);
        doAnswer(invocation -> {
            writeDist(Path.of(invocation.getArgument(0, String.class)));
            jdbc.update("UPDATE vue_generation_task SET attempt_no = attempt_no + 1 WHERE id = ?", id);
            return new VueProjectBuilder.BuildResult(true, null);
        }).when(builder).buildProject(anyString(), any());
        coordinator.execute(id);
        assertEquals(VueGenerationTaskStatus.BUILDING, mapper.selectOneById(id).getStatus());
        assertEquals(3L, mapper.selectOneById(id).getAttemptNo());
        assertNull(mapper.selectOneById(id).getDistRef());
    }

    /** 文件保存后任务才过期时，条件 SQL 拒绝发布，未引用目录不能通过预览接口读取。 */
    @Test
    void expiryBetweenFilePublicationAndDatabaseCommitLeavesNoPreview() throws Exception {
        long id = queueBuild("publish-race", false);
        successfulBuilder();
        doAnswer(invocation -> {
            String reference = (String) invocation.callRealMethod();
            expire(id);
            return reference;
        }).when(workspace).publishDist(any(), any());
        coordinator.execute(id);
        assertTrue(Files.exists(storage.resolve("42/" + id + "/published-2/index.html")));
        assertNull(mapper.selectOneById(id).getDistRef());
        assertThrows(BusinessException.class, () -> workspace.resolvePreviewFile(id, 7, ""));
    }

    /** 提交 READY 时数据库故障继续抛出，已经保存的文件不会被当成已发布版本。 */
    @Test
    void databaseFailureAfterSavingFilesDoesNotExposePreview() throws Exception {
        long id = queueBuild("db-failure", false);
        successfulBuilder();
        doThrow(new DataAccessResourceFailureException("模拟提交失败")).when(tasks).completeBuild(eq(id), anyLong(), anyString());
        assertThrows(DataAccessResourceFailureException.class, () -> coordinator.execute(id));
        assertEquals(VueGenerationTaskStatus.BUILDING, mapper.selectOneById(id).getStatus());
        assertNull(mapper.selectOneById(id).getDistRef());
        assertThrows(BusinessException.class, () -> workspace.resolvePreviewFile(id, 7, ""));
    }

    /** 并发消费同一任务只执行一次构建，其余调用领取失败后直接返回。 */
    @Test
    void concurrentConsumersOnlyExecuteOneBuild() throws Exception {
        long id = queueBuild("concurrent", false);
        CountDownLatch building = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(invocation -> {
            building.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            writeDist(Path.of(invocation.getArgument(0, String.class)));
            return new VueProjectBuilder.BuildResult(true, null);
        }).when(builder).buildProject(anyString(), any());
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> coordinator.execute(id));
            try {
                assertTrue(building.await(5, TimeUnit.SECONDS));
                workers.submit(() -> coordinator.execute(id)).get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
        }
        assertEquals(VueGenerationTaskStatus.READY, mapper.selectOneById(id).getStatus());
        verify(builder).buildProject(anyString(), any());
    }

    /** 外层事务被暂停，npm 运行时无事务，独立构建结果不随调用者回滚。 */
    @Test
    void buildSuspendsCallerTransaction() throws Exception {
        long id = queueBuild("outer-transaction", false);
        successfulBuilder();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            coordinator.execute(id);
            status.setRollbackOnly();
        });
        assertEquals(VueGenerationTaskStatus.READY, mapper.selectOneById(id).getStatus());
    }

    /** 不存在或还没完成生成的任务不能触发构建。 */
    @Test
    void ineligibleTaskDoesNotRunBuild() {
        coordinator.execute(999);
        long id = tasks.submit(new VueGenerationTaskSubmitRequest(42, 7, "queued", "作品集", null));
        coordinator.execute(id);
        verifyNoInteractions(builder, workspace);
    }

    /** 使用本机已有 Vue/Vite 执行真实 npm 构建，再通过真实预览控制器读取 HTML、JS、CSS。 */
    @Test
    @EnabledIfEnvironmentVariable(named = "VUE_BUILD_TEST_MODULES", matches = ".+")
    void realVueBuildProducesReadyVersionAndLoadableAssets() throws Exception {
        long id = queueBuild("real-vue", true);
        String before = sources.calculateSourceHash(fixedSource(id));
        coordinator(new VueProjectBuilder()).execute(id);
        VueGenerationTask task = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.READY, task.getStatus(), task.getErrorSummary());
        assertEquals(before, sources.calculateSourceHash(fixedSource(id)));
        MockMvc mvc = previewMvc();
        String html = mvc.perform(get("/vue-tasks/" + id + "/preview/"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        var assets = Pattern.compile("(?:src|href)=\"(\\./assets/[^\"?#]+\\.(?:js|css))\"").matcher(html);
        AtomicInteger loaded = new AtomicInteger();
        while (assets.find()) {
            byte[] body = mvc.perform(get("/vue-tasks/" + id + "/preview/" + assets.group(1).substring(2)))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
            assertTrue(body.length > 0);
            loaded.incrementAndGet();
        }
        assertTrue(loaded.get() >= 2, "应能读取实际生成的 JS 和 CSS");
        // 显式指定输出目录时保留已验证的产物，供后续浏览器冒烟测试使用。
        String smokeOutput = System.getenv("VUE_BUILD_SMOKE_OUTPUT");
        if (smokeOutput != null) {
            Path published = storage.resolve(task.getDistRef());
            Path output = Path.of(smokeOutput);
            try (var files = Files.walk(published)) {
                for (Path file : files.toList()) {
                    Path target = output.resolve(published.relativize(file));
                    if (Files.isDirectory(file)) {
                        Files.createDirectories(target);
                    } else {
                        Files.copy(file, target, StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
        }
    }

    /** Generation fixture runs in its own JVM; all handoff state is in MySQL and the shared volume. */
    public static void main(String[] args) throws Exception {
        if (args.length != 3 || !System.getenv("VUE_TASK_TEST_MYSQL_URL").matches(
                "jdbc:mysql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/web_forge_vue_task_test_[a-f0-9]+(?:\\?.*)?")) {
            throw new IllegalArgumentException("Expected a disposable Vue task database");
        }
        setUpDatabase();
        long id = Long.parseLong(args[0]);
        var tasks = new VueGenerationTaskServiceImpl(mapper, transactions, 128, 120, new SimpleMeterRegistry());
        var source = new VueTaskWorkspaceServiceImpl(mapper, args[1], new VueSharedArtifacts(args[2]));
        var claim = tasks.claimGeneration(id, 120).orElseThrow();
        Path project = source.prepareWorkspace(claim);
        writeVueFixture(project);
        Files.writeString(Files.createDirectory(project.resolve("public")).resolve("version.txt"), "task-" + id);
        String reference = source.freezeSource(claim, source.calculateSourceHash(project));
        assertTrue(tasks.completeGeneration(id, claim.attemptNo(), reference, 120));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "VUE_BUILD_TEST_MODULES", matches = ".+")
    void producerExitsBeforeAnotherWorkspaceBuildsAndAThirdServesTheVersion() throws Exception {
        Path mount = Files.createDirectory(temporaryRoot.resolve("artifacts"));
        Path producerRoot = temporaryRoot.resolve("producer");
        long id = tasks.submit(new VueGenerationTaskSubmitRequest(42, 7, "handoff", "生成作品集", null));
        Path arguments = temporaryRoot.resolve("producer.args");
        Files.writeString(arguments, "-cp\n\"" + System.getProperty("java.class.path").replace('\\', '/') + "\"\n"
                + getClass().getName());
        Path output = temporaryRoot.resolve("producer.log");
        Process producer = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + arguments, Long.toString(id), producerRoot.toString(), mount.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(producer.waitFor(45, TimeUnit.SECONDS), "generation JVM timed out");
            assertEquals(0, producer.exitValue(), new String(Files.readAllBytes(output), java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            if (producer.isAlive()) producer.destroyForcibly().waitFor();
        }
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, mapper.selectOneById(id).getStatus());
        Files.move(producerRoot, temporaryRoot.resolve("producer-offline"));

        var shared = new VueSharedArtifacts(mount.toString());
        Path buildRoot = temporaryRoot.resolve("build-node");
        var buildSource = new VueTaskWorkspaceServiceImpl(mapper, buildRoot.toString(), shared);
        workspace = new VueBuildWorkspaceServiceImpl(mapper, buildSource, buildRoot.toString(), shared);
        coordinator(new VueProjectBuilder()).execute(id);
        VueGenerationTask task = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.READY, task.getStatus(), task.getErrorSummary());
        assertTrue(task.getSourceRef().matches("shared-v1/42/" + id + "/source-1/[0-9a-f]{64}"));
        assertTrue(task.getDistRef().matches("shared-v1/42/" + id + "/dist-2/[0-9a-f]{64}"));
        Files.move(buildRoot, temporaryRoot.resolve("build-offline"));

        Path previewRoot = temporaryRoot.resolve("preview-node");
        var previewSource = new VueTaskWorkspaceServiceImpl(mapper, previewRoot.toString(), shared);
        workspace = new VueBuildWorkspaceServiceImpl(mapper, previewSource, previewRoot.toString(), shared);
        MockMvc preview = previewMvc();
        String html = preview.perform(get("/vue-tasks/" + id + "/preview/")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(html.contains("./assets/"));
        preview.perform(get("/vue-tasks/" + id + "/preview/version.txt"))
                .andExpect(status().isOk()).andExpect(content().string("task-" + id));
        assertFalse(Files.exists(previewRoot));

        long next = tasks.submit(new VueGenerationTaskSubmitRequest(42, 7, "followup", "改标题", id));
        Path followup = previewSource.prepareWorkspace(tasks.claimGeneration(next, 120).orElseThrow());
        assertEquals("task-" + id, Files.readString(followup.resolve("public/version.txt")));
        assertFalse(Files.exists(followup.resolve("node_modules")));
        assertFalse(Files.exists(followup.resolve("dist")));
    }

    /** 三个本地工作区交接共享版本；仅替换构建命令，不依赖 npm 或真实模型。 */
    @Test
    void separateWorkspacesUseSharedSourceAndPreviewWithoutOriginalLocalDirectories() throws Exception {
        Path mount = Files.createDirectory(temporaryRoot.resolve("handoff-artifacts"));
        Path producerRoot = temporaryRoot.resolve("handoff-producer");
        var producer = new VueTaskWorkspaceServiceImpl(mapper, producerRoot.toString(),
                new VueSharedArtifacts(mount.toString()));
        long id = tasks.submit(new VueGenerationTaskSubmitRequest(42, 7, "storage-handoff", "生成共享版本", null));
        var claim = tasks.claimGeneration(id, 120).orElseThrow();
        Path project = producer.prepareWorkspace(claim);
        Files.writeString(project.resolve("App.vue"), "<template>shared version</template>");
        Files.writeString(project.resolve("package.json"), "{}");
        String hash = producer.calculateSourceHash(project);
        String sourceRef = producer.freezeSource(claim, hash);
        assertTrue(tasks.completeGeneration(id, claim.attemptNo(), sourceRef, 120));
        assertTrue(sourceRef.matches("shared-v1/42/" + id + "/source-1/[0-9a-f]{64}"));
        Files.move(producerRoot, temporaryRoot.resolve("handoff-producer-offline"));
        assertFalse(Files.exists(producerRoot));

        Path buildRoot = temporaryRoot.resolve("handoff-builder");
        var buildSources = new VueTaskWorkspaceServiceImpl(mapper, buildRoot.toString(),
                new VueSharedArtifacts(mount.toString()));
        workspace = new VueBuildWorkspaceServiceImpl(mapper, buildSources, buildRoot.toString(),
                new VueSharedArtifacts(mount.toString()));
        successfulBuilder();
        coordinator(builder).execute(id);
        var ready = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.READY, ready.getStatus(), ready.getErrorSummary());
        assertEquals(sourceRef, ready.getSourceRef());
        assertTrue(ready.getDistRef().matches("shared-v1/42/" + id + "/dist-2/[0-9a-f]{64}"));
        assertEquals("<template>shared version</template>",
                Files.readString(buildRoot.resolve("42/" + id + "/build-2/project/App.vue")));
        assertFalse(Files.exists(mount.resolve(sourceRef).resolve("package-lock.json")));
        verify(builder).buildProject(anyString(), any());
        Files.move(buildRoot, temporaryRoot.resolve("handoff-builder-offline"));
        assertFalse(Files.exists(buildRoot));

        Path previewRoot = temporaryRoot.resolve("handoff-preview");
        var previewSources = new VueTaskWorkspaceServiceImpl(mapper, previewRoot.toString(),
                new VueSharedArtifacts(mount.toString()));
        workspace = new VueBuildWorkspaceServiceImpl(mapper, previewSources, previewRoot.toString(),
                new VueSharedArtifacts(mount.toString()));
        var preview = previewMvc();
        preview.perform(get("/vue-tasks/" + id + "/preview/"))
                .andExpect(status().isOk()).andExpect(content().string("<html>版本预览</html>"));
        preview.perform(get("/vue-tasks/" + id + "/preview/assets/main.js"))
                .andExpect(status().isOk()).andExpect(content().string("console.log('ready')"));
        assertFalse(Files.exists(previewRoot), "预览只依赖共享版本，不需要重建原本地目录");

        long next = tasks.submit(new VueGenerationTaskSubmitRequest(42, 7, "storage-followup", "改标题", id));
        Path followup = previewSources.prepareWorkspace(tasks.claimGeneration(next, 120).orElseThrow());
        assertEquals("<template>shared version</template>", Files.readString(followup.resolve("App.vue")));
        assertFalse(Files.exists(followup.resolve("package-lock.json")));
        assertFalse(Files.exists(followup.resolve("dist")));
    }

    /** 使用 Spring 类代理和事务拦截器验证 NOT_SUPPORTED 的实际行为。 */
    private VueBuildCoordinator coordinator(VueProjectBuilder selectedBuilder) {
        ProxyFactory proxy = new ProxyFactory(new VueBuildCoordinator(tasks, workspace, selectedBuilder, 120));
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
        return (VueBuildCoordinator) proxy.getProxy();
    }

    /** 提交并完成生成阶段，创建真实固定源码作为构建输入。 */
    private long queueBuild(String requestId, boolean realVue) throws Exception {
        long id = tasks.submit(new VueGenerationTaskSubmitRequest(42, 7, requestId, "生成作品集", null));
        var claim = tasks.claimGeneration(id, 120).orElseThrow();
        Path project = sources.prepareWorkspace(claim);
        if (realVue) {
            writeVueFixture(project);
        } else {
            Files.writeString(project.resolve("package.json"), "{}");
            Files.writeString(project.resolve("App.vue"), "固定源码 " + id);
        }
        String reference = sources.freezeSource(claim, sources.calculateSourceHash(project));
        assertTrue(tasks.completeGeneration(id, claim.attemptNo(), reference, 120));
        return id;
    }

    /** 模拟 npm 仅修改构建副本，同时产生最小完整产物。 */
    private void successfulBuilder() {
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            Path project = Path.of(invocation.getArgument(0, String.class));
            Files.writeString(project.resolve("package-lock.json"), "构建时生成的锁文件");
            writeDist(project);
            return new VueProjectBuilder.BuildResult(true, null);
        }).when(builder).buildProject(anyString(), any());
    }

    /** 创建普通 HTML、JS、CSS，验证复制和 HTTP 读取。 */
    private void writeDist(Path project) throws Exception {
        Path assets = Files.createDirectories(project.resolve("dist/assets"));
        Files.writeString(assets.getParent().resolve("index.html"), "<html>版本预览</html>");
        Files.writeString(assets.resolve("main.js"), "console.log('ready')");
        Files.writeString(assets.resolve("main.css"), "body{color:blue}");
    }

    /** 用本机现成依赖构建真实 Vue 单文件组件，项目自身无联网安装依赖。 */
    private static void writeVueFixture(Path project) throws Exception {
        Path modules = Path.of(System.getenv("VUE_BUILD_TEST_MODULES")).toAbsolutePath();
        Path vite = modules.resolve("vite/bin/vite.js");
        Path plugin = modules.resolve("@vitejs/plugin-vue/dist/index.mjs");
        Path vue = modules.resolve("vue/dist/vue.esm-bundler.js");
        assertTrue(Files.isRegularFile(vite) && Files.isRegularFile(plugin) && Files.isRegularFile(vue));
        String command = "node \"" + vite.toString().replace('\\', '/') + "\" build";
        Files.writeString(project.resolve("package.json"), JSONUtil.toJsonStr(Map.of("name", "vue-task-real-build",
                "version", "1.0.0", "type", "module", "scripts", Map.of("build", command))));
        Files.writeString(project.resolve("vite.config.mjs"), "import vue from '" + plugin.toUri() + "';\n"
                + "export default {base:'./',plugins:[vue()],resolve:{alias:{vue:'" + vue.toString().replace('\\', '/') + "'}}};\n");
        Files.writeString(project.resolve("index.html"), """
                <!doctype html><html><head><meta charset="utf-8"><title>Vue 版本预览</title></head>
                <body><div id="app"></div><script type="module" src="./src/main.js"></script></body></html>
                """);
        Files.createDirectories(project.resolve("src"));
        Files.writeString(project.resolve("src/main.js"), "import {createApp} from 'vue';import App from './App.vue';createApp(App).mount('#app');");
        Files.writeString(project.resolve("src/App.vue"), """
                <template><main><h1>真实 Vue 构建预览</h1><p>固定源码与构建产物相互独立。</p></main></template>
                <style>body{font-family:system-ui;background:#101827;color:#e5edf8;padding:48px}h1{color:#60a5fa}</style>
                """);
    }

    /** 通过真实控制器测试发布版本，每次请求使用明确的测试用户。 */
    private MockMvc previewMvc() {
        UserService users = mock(UserService.class);
        when(users.getLoginUser(any())).thenReturn(User.builder().id(7L).build());
        return MockMvcBuilders.standaloneSetup(new VueTaskPreviewController(users, workspace)).build();
    }

    /** 只操作本例任务的截止时间，再调用实际超时收尾服务。 */
    private void expire(long taskId) {
        jdbc.update("UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE id = ?", taskId);
        assertEquals(1, tasks.expireTasks(10));
    }

    /** 定位数据库当前引用的固定源码。 */
    private Path fixedSource(long taskId) {
        return storage.resolve(mapper.selectOneById(taskId).getSourceRef());
    }
}
