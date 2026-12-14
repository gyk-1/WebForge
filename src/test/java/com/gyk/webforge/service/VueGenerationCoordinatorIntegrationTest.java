package com.gyk.webforge.service;

import com.gyk.webforge.core.AiCodeGeneratorFacade;
import com.gyk.webforge.core.coordinator.VueGenerationCoordinator;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.mapper.ChatHistoryMapper;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskSubmitRequest;
import com.gyk.webforge.model.dto.vuetask.VueTaskStreamResult;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.service.impl.ChatHistoryServiceImpl;
import com.gyk.webforge.service.impl.VueGenerationTaskServiceImpl;
import com.gyk.webforge.service.impl.VueTaskWorkspaceServiceImpl;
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
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 使用独立本地 MySQL 和真实目录验证协调器；模型生成通过门面替身控制。 */
@EnabledIfEnvironmentVariable(named = "VUE_TASK_TEST_MYSQL_URL",
        matches = "jdbc:mysql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/web_forge_vue_task_test_[a-f0-9]+(?:\\?.*)?")
@org.junit.jupiter.api.Tag("external-service")
class VueGenerationCoordinatorIntegrationTest {

    @TempDir
    Path temporaryRoot;

    private static JdbcTemplate jdbc;
    private static VueGenerationTaskMapper mapper;
    private static ChatHistoryMapper chatMapper;
    private static FlexTransactionManager transactionManager;
    private VueGenerationTaskService taskService;
    private VueTaskWorkspaceService workspace;
    private ChatHistoryServiceImpl history;
    private AiCodeGeneratorFacade generator;
    private VueTaskEventService taskEvents;
    private VueGenerationCoordinator coordinator;

    /** 只在显式指定的临时测试库建表，复用项目实际的 MyBatis-Flex 事务管理器。 */
    @BeforeAll
    static void setUpDatabase() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(System.getenv("VUE_TASK_TEST_MYSQL_URL"),
                System.getenv("VUE_TASK_TEST_MYSQL_USER"), System.getenv("VUE_TASK_TEST_MYSQL_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS app (
                    id BIGINT PRIMARY KEY,
                    userId BIGINT NOT NULL,
                    codeGenType VARCHAR(64) NOT NULL,
                    isDelete TINYINT NOT NULL DEFAULT 0
                ) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS chat_history (
                    id BIGINT PRIMARY KEY,
                    message TEXT NOT NULL,
                    messageType VARCHAR(32) NOT NULL,
                    appId BIGINT NOT NULL,
                    userId BIGINT NOT NULL,
                    createTime DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                    updateTime DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                    isDelete TINYINT NOT NULL DEFAULT 0
                ) ENGINE=InnoDB
                """);
        VueTaskTestSchema.initialize(dataSource);
        FlexSqlSessionFactoryBean factory = new FlexSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new ClassPathResource("mapper/VueGenerationTaskMapper.xml"));
        var sqlSessionFactory = factory.getObject();
        sqlSessionFactory.getConfiguration().addMapper(ChatHistoryMapper.class);
        SqlSessionTemplate session = new SqlSessionTemplate(sqlSessionFactory);
        mapper = session.getMapper(VueGenerationTaskMapper.class);
        chatMapper = session.getMapper(ChatHistoryMapper.class);
        transactionManager = new FlexTransactionManager();
    }

    /** 每例重置独立库夹具，聊天服务真实入库，只对生成门面设置可控替身。 */
    @BeforeEach
    void setUp() {
        jdbc.update("DELETE FROM chat_history");
        jdbc.update("DELETE FROM vue_generation_task");
        jdbc.update("DELETE FROM app");
        jdbc.update("INSERT INTO app (id, userId, codeGenType) VALUES (42, 7, 'vue_project')");
        taskService = new VueGenerationTaskServiceImpl(mapper, transactionManager, 128, 120, new SimpleMeterRegistry());
        workspace = spy(new VueTaskWorkspaceServiceImpl(mapper, temporaryRoot.resolve("storage").toString()));
        history = spy(new ChatHistoryServiceImpl());
        ReflectionTestUtils.setField(history, "mapper", chatMapper);
        generator = mock(AiCodeGeneratorFacade.class);
        taskEvents = mock(VueTaskEventService.class);
        VueGenerationCoordinator target = new VueGenerationCoordinator(taskService, workspace, generator,
                history, taskEvents, transactionManager, 300, 120);
        ProxyFactory proxy = new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(transactionManager, new AnnotationTransactionAttributeSource()));
        coordinator = (VueGenerationCoordinator) proxy.getProxy();
    }

    /** 目录只准备一次并先计算摘要，再交给门面生成；有变更时固定原目录并原子提交状态与聊天。 */
    @Test
    void changedSourceQueuesBuildAndPersistsChatExactlyOnce() throws Exception {
        long taskId = submit("first");
        stubGeneration("<template>作品集</template>", "已完成作品集", true, () -> { });
        doAnswer(invocation -> {
            assertEquals(2, chatCount());
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(taskEvents).finish(taskId);
        coordinator.execute(taskId);
        VueGenerationTask task = mapper.selectOneById(taskId);
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, task.getStatus());
        assertEquals(1L, task.getAttemptNo());
        Path project = temporaryRoot.resolve("storage").resolve(task.getSourceRef());
        assertEquals("<template>作品集</template>", Files.readString(project.resolve("App.vue")));
        assertEquals(workspace.calculateSourceHash(project), Files.readString(project.getParent().resolve(".frozen")));
        assertEquals(List.of("生成个人作品集", "已完成作品集"), jdbc.queryForList("SELECT message FROM chat_history ORDER BY id", String.class));
        coordinator.execute(taskId);
        verify(workspace, times(1)).prepareWorkspace(any());
        var order = inOrder(workspace, generator);
        order.verify(workspace).prepareWorkspace(any());
        order.verify(workspace).calculateSourceHash(project);
        order.verify(generator).generateVueTaskCodeStream(any(), eq(project), any());
        order.verify(workspace).calculateSourceHash(project);
        order.verify(workspace).freezeSource(any(), anyString());
        verify(generator, times(1)).generateVueTaskCodeStream(any(), eq(project), any());
        var outputOrder = inOrder(taskEvents);
        outputOrder.verify(taskEvents).append(taskId, "展示内容");
        outputOrder.verify(taskEvents).finish(taskId);
        assertEquals(2, chatCount());
    }

    /** 只有文本时进入 NO_CHANGE，空回复也保存可读的收尾说明。 */
    @Test
    void textOnlyGenerationCompletesWithoutBuild() {
        long id = submit("text");
        stubGeneration(null, "", false, () -> { });
        coordinator.execute(id);
        assertEquals(VueGenerationTaskStatus.NO_CHANGE, mapper.selectOneById(id).getStatus());
        assertNull(mapper.selectOneById(id).getSourceRef());
        assertEquals(2, chatCount());
        assertTrue(jdbc.queryForList("SELECT message FROM chat_history", String.class).contains("本轮生成结束，未返回文本回复。"));
    }

    @Test
    void previewFlushesWhileModelIsRunningAndBatchesTheRemainingChunksInOrder() throws Exception {
        long id = submit("timed-batch");
        var gate = reactor.core.publisher.Sinks.empty();
        var firstWrite = new CountDownLatch(1);
        var writes = new java.util.concurrent.CopyOnWriteArrayList<String>();
        when(generator.generateVueTaskCodeStream(any(), any(), any())).thenAnswer(call -> {
            Consumer<VueTaskStreamResult> summary = call.getArgument(2);
            return Flux.just("先").concatWith(gate.asMono().thenMany(Flux.range(0, 96).map(n -> "片")))
                    .doOnComplete(() -> summary.accept(new VueTaskStreamResult("完整回复", false, false)));
        });
        doAnswer(call -> {
            writes.add(call.getArgument(1));
            firstWrite.countDown();
            return null;
        }).when(taskEvents).append(eq(id), anyString());
        try (var executor = Executors.newSingleThreadExecutor()) {
            var run = executor.submit(() -> coordinator.execute(id));
            try {
                assertTrue(firstWrite.await(8, TimeUnit.SECONDS));
                assertEquals(List.of("先"), writes);
                assertEquals(VueGenerationTaskStatus.GENERATING, mapper.selectOneById(id).getStatus());
            } finally {
                gate.tryEmitEmpty();
            }
            run.get(8, TimeUnit.SECONDS);
        }
        assertEquals("先" + "片".repeat(96), String.join("", writes));
        assertTrue(writes.stream().allMatch(batch -> batch.length() <= 32));
        verify(taskEvents).finish(id);
    }

    @Test
    void previewOutageKeepsGeneratingAndCommitsFinalHistory() {
        long id = submit("preview-down");
        when(generator.generateVueTaskCodeStream(any(), any(), any())).thenAnswer(call -> {
            Consumer<VueTaskStreamResult> summary = call.getArgument(2);
            return Flux.range(1, 96).map(n -> "片段").doOnComplete(() ->
                    summary.accept(new VueTaskStreamResult("完整回复", false, false)));
        });
        doThrow(new DataAccessResourceFailureException("Redis unavailable"))
                .when(taskEvents).append(eq(id), anyString());
        doThrow(new DataAccessResourceFailureException("Redis unavailable")).when(taskEvents).finish(id);
        coordinator.execute(id);
        verify(taskEvents, times(1)).append(eq(id), anyString());
        verify(taskEvents).finish(id);
        assertEquals(VueGenerationTaskStatus.NO_CHANGE, mapper.selectOneById(id).getStatus());
        assertEquals(List.of("生成个人作品集", "完整回复"),
                jdbc.queryForList("SELECT message FROM chat_history ORDER BY id", String.class));
    }

    /** 工具成功却写回相同内容时仍为 NO_CHANGE，所选基准源码保持原样。 */
    @Test
    void rewritingIdenticalContentDoesNotQueueBuild() throws Exception {
        long baseId = submit("base");
        stubGeneration("相同内容", "生成完成", true, () -> { });
        coordinator.execute(baseId);
        assertTrue(taskService.claimBuild(baseId, 60).isPresent());
        VueGenerationTask base = mapper.selectOneById(baseId);
        assertTrue(taskService.completeBuild(baseId, base.getAttemptNo(), "dist/base"));
        String baseRef = base.getSourceRef();
        long id = submit("same");
        stubGeneration("相同内容", "工具执行成功", true, () -> { });
        coordinator.execute(id);
        assertEquals(VueGenerationTaskStatus.NO_CHANGE, mapper.selectOneById(id).getStatus());
        assertEquals("相同内容", Files.readString(temporaryRoot.resolve("storage").resolve(baseRef).resolve("App.vue")));
        assertEquals(4, chatCount());
    }

    /** 是否构建以实际内容为准，摘要中的工具布尔标记不代替源码比较。 */
    @Test
    void actualSourceChangeTakesPrecedenceOverToolFlag() {
        long id = submit("hash");
        stubGeneration("真实修改", "摘要未记录修改工具", false, () -> { });
        coordinator.execute(id);
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, mapper.selectOneById(id).getStatus());
    }

    /** 模型中断时生成失败与错误聊天一起提交，重复执行不会重复写历史。 */
    @Test
    void generationFailurePersistsFailedStateAndChat() {
        long id = submit("failure");
        when(generator.generateVueTaskCodeStream(any(), any(), any())).thenReturn(Flux.error(new IllegalStateException("模拟模型中断")));
        coordinator.execute(id);
        VueGenerationTask task = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.GEN_FAILED, task.getStatus());
        assertEquals("GENERATION_FAILED", task.getErrorCode());
        assertEquals("模拟模型中断", task.getErrorSummary());
        assertEquals(2, chatCount());
        coordinator.execute(id);
        assertEquals(2, chatCount());
        verify(generator).generateVueTaskCodeStream(any(), any(), any());
    }

    /** 成功流漏掉完成摘要时不能当成正常结束，也不会固定源码。 */
    @Test
    void missingCompletionSummaryIsGenerationFailure() {
        long id = submit("missing-summary");
        when(generator.generateVueTaskCodeStream(any(), any(), any())).thenReturn(Flux.just("缺少摘要"));
        coordinator.execute(id);
        assertEquals(VueGenerationTaskStatus.GEN_FAILED, mapper.selectOneById(id).getStatus());
        assertEquals(2, chatCount());
    }

    /** 用户消息已插入而 AI 消息失败时，状态、用户消息都回滚，固定目录作为未引用现场保留。 */
    @Test
    void chatFailureRollsBackSuccessfulTaskTransition() {
        long id = submit("rollback-success");
        stubGeneration("源码", "正常摘要", true, () -> { });
        doThrow(new DataAccessResourceFailureException("模拟聊天数据库故障"))
                .when(history).addChatMessage(anyLong(), anyString(), eq("ai"), anyLong());
        assertThrows(DataAccessResourceFailureException.class, () -> coordinator.execute(id));
        VueGenerationTask task = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.GENERATING, task.getStatus());
        assertNull(task.getSourceRef());
        assertEquals(0, chatCount());
        assertTrue(Files.exists(temporaryRoot.resolve("storage/42/" + id + "/generation-1/.frozen")));
    }

    /** 保存返回 false 也属于事务失败，不能留下单条用户消息或成功任务状态。 */
    @Test
    void falseChatSaveRollsBackNoChangeTransition() {
        long id = submit("false-save");
        stubGeneration(null, "正常摘要", false, () -> { });
        doReturn(false).when(history).addChatMessage(anyLong(), anyString(), eq("ai"), anyLong());
        assertThrows(BusinessException.class, () -> coordinator.execute(id));
        assertEquals(VueGenerationTaskStatus.GENERATING, mapper.selectOneById(id).getStatus());
        assertEquals(0, chatCount());
    }

    /** 失败收尾的聊天插入异常时，同样回滚 GEN_FAILED，数据库异常继续向调用方传播。 */
    @Test
    void chatFailureRollsBackFailedTaskTransition() {
        long id = submit("rollback-failure");
        when(generator.generateVueTaskCodeStream(any(), any(), any())).thenReturn(Flux.error(new IllegalStateException("模型错误")));
        doThrow(new DataAccessResourceFailureException("数据库中断"))
                .when(history).addChatMessage(anyLong(), anyString(), eq("ai"), anyLong());
        assertThrows(DataAccessResourceFailureException.class, () -> coordinator.execute(id));
        assertEquals(VueGenerationTaskStatus.GENERATING, mapper.selectOneById(id).getStatus());
        assertEquals(0, chatCount());
    }

    /** 生成链路中的数据库故障不会被转换成模型失败，更不会被当成正常执行结束。 */
    @Test
    void generationDatabaseFailurePropagatesWithoutFailureCommit() {
        long id = submit("database-error");
        when(generator.generateVueTaskCodeStream(any(), any(), any()))
                .thenReturn(Flux.error(new DataAccessResourceFailureException("数据库故障")));
        assertThrows(DataAccessResourceFailureException.class, () -> coordinator.execute(id));
        assertEquals(VueGenerationTaskStatus.GENERATING, mapper.selectOneById(id).getStatus());
        assertEquals(0, chatCount());
    }

    /** 超时收尾先发生时，迟到的完成不改终态、不追加聊天。 */
    @Test
    void expiredTaskRejectsLateCompletionAndChat() {
        long id = submit("expired");
        stubGeneration(null, "迟到结果", false, () -> {
            jdbc.update("UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE id = ?", id);
            assertEquals(1, taskService.expireTasks(10));
        });
        coordinator.execute(id);
        assertEquals(VueGenerationTaskStatus.GEN_FAILED, mapper.selectOneById(id).getStatus());
        assertEquals("GENERATION_TIMEOUT", mapper.selectOneById(id).getErrorCode());
        assertEquals(0, chatCount());
    }

    /** 当前尝试号改变后，旧执行者不能修改状态或保存聊天。 */
    @Test
    void staleAttemptCannotCommitResultOrChat() {
        long id = submit("stale");
        stubGeneration(null, "旧尝试", false,
                () -> jdbc.update("UPDATE vue_generation_task SET attempt_no = attempt_no + 1 WHERE id = ?", id));
        coordinator.execute(id);
        assertEquals(VueGenerationTaskStatus.GENERATING, mapper.selectOneById(id).getStatus());
        assertEquals(2L, mapper.selectOneById(id).getAttemptNo());
        assertEquals(0, chatCount());
    }

    /** 同一任务并发进入时只领取一次，另一个消费者直接返回。 */
    @Test
    void concurrentConsumersOnlyRunOneGeneration() throws Exception {
        long id = submit("concurrent");
        CountDownLatch generating = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        stubGeneration(null, "完成", false, () -> {
            generating.countDown();
            try {
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(error);
            }
        });
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> coordinator.execute(id));
            try {
                assertTrue(generating.await(5, TimeUnit.SECONDS));
                workers.submit(() -> coordinator.execute(id)).get(5, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
        }
        assertEquals(VueGenerationTaskStatus.NO_CHANGE, mapper.selectOneById(id).getStatus());
        assertEquals(2, chatCount());
        verify(generator).generateVueTaskCodeStream(any(), any(), any());
    }

    /** 调用者已有事务时通过 Spring 代理暂停，生成不占事务，内部提交不受外层回滚影响。 */
    @Test
    void generationSuspendsCallerTransactionAndCommitsIndependently() {
        long id = submit("outer-transaction");
        stubGeneration(null, "完成", false, () -> { });
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            coordinator.execute(id);
            status.setRollbackOnly();
        });
        assertEquals(VueGenerationTaskStatus.NO_CHANGE, mapper.selectOneById(id).getStatus());
        assertEquals(2, chatCount());
    }

    /** 不存在或已过期的排队任务不会创建目录或调用 AI。 */
    @Test
    void missingAndExpiredQueuedTasksAreNotExecuted() {
        coordinator.execute(999);
        long id = submit("expired-queue");
        jdbc.update("UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND WHERE id = ?", id);
        coordinator.execute(id);
        verifyNoInteractions(generator, history);
        assertEquals(VueGenerationTaskStatus.QUEUED, mapper.selectOneById(id).getStatus());
        assertFalse(Files.exists(temporaryRoot.resolve("storage")));
    }

    /** 用真实文件变更代替模型响应，检查生成时没有事务，并模拟一次完成摘要。 */
    private void stubGeneration(String body, String response, boolean toolSuccess, Runnable beforeCompletion) {
        when(generator.generateVueTaskCodeStream(any(), any(), any())).thenAnswer(invocation -> {
            Path project = invocation.getArgument(1);
            Consumer<VueTaskStreamResult> complete = invocation.getArgument(2);
            return Mono.fromCallable(() -> {
                assertFalse(TransactionSynchronizationManager.isActualTransactionActive(), "AI 生成不能持有数据库事务");
                assertTrue(Files.isDirectory(project), "协调器应在调用门面前准备目录");
                if (body != null) {
                    Files.writeString(project.resolve("App.vue"), body);
                }
                beforeCompletion.run();
                complete.accept(new VueTaskStreamResult(response, toolSuccess, false));
                return "展示内容";
            }).flux();
        });
    }

    /** 复用真实提交服务创建排队任务。 */
    private long submit(String requestId) {
        return taskService.submit(new VueGenerationTaskSubmitRequest(42, 7, requestId, "生成个人作品集", null));
    }

    /** 查询真实数据库中的聊天条数，验证状态与聊天的原子性。 */
    private int chatCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM chat_history", Integer.class);
    }
}
