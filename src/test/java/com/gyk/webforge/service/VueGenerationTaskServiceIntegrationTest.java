package com.gyk.webforge.service;

import com.gyk.webforge.config.JsonConfig;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueBuildTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskSubmitRequest;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskBaseKind;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.model.vo.vuetask.VueTaskProgressVO;
import com.gyk.webforge.service.impl.VueGenerationTaskServiceImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.gyk.webforge.config.VueTaskMqProperties;
import com.gyk.webforge.mq.VueTaskMessagePublisher;
import com.gyk.webforge.schedule.VueTaskDispatchScheduler;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.client.producer.SendResult;
import org.apache.rocketmq.client.producer.SendStatus;
import org.apache.rocketmq.common.message.Message;
import com.mybatisflex.spring.FlexSqlSessionFactoryBean;
import com.mybatisflex.spring.FlexTransactionManager;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import com.gyk.webforge.support.VueTaskTestSchema;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 使用空的本地测试库，名称必须是 web_forge_vue_task_test_ 加十六进制后缀。 */
@EnabledIfEnvironmentVariable(named = "VUE_TASK_TEST_MYSQL_URL",
        matches = "jdbc:mysql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/web_forge_vue_task_test_[a-f0-9]+(?:\\?.*)?")
@org.junit.jupiter.api.Tag("external-service")
class VueGenerationTaskServiceIntegrationTest {

    private static final String PROMPT = "把首页按钮改成蓝色";
    private static JdbcTemplate jdbc;
    private static VueGenerationTaskMapper mapper;
    private static org.apache.ibatis.session.SqlSessionFactory sqlSessions;
    private static FlexTransactionManager transactionManager;
    private static SimpleMeterRegistry meters;

    @BeforeAll
    static void setUpDatabase() throws Exception {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                System.getenv("VUE_TASK_TEST_MYSQL_URL"),
                System.getenv("VUE_TASK_TEST_MYSQL_USER"),
                System.getenv("VUE_TASK_TEST_MYSQL_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS app (
                    id BIGINT PRIMARY KEY,
                    userId BIGINT NOT NULL,
                    codeGenType VARCHAR(64) NOT NULL,
                    isDelete TINYINT NOT NULL DEFAULT 0
                ) ENGINE=InnoDB
                """);
        VueTaskTestSchema.initialize(dataSource);
        FlexSqlSessionFactoryBean factory = new FlexSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new ClassPathResource("mapper/VueGenerationTaskMapper.xml"));
        sqlSessions = factory.getObject();
        mapper = new SqlSessionTemplate(sqlSessions).getMapper(VueGenerationTaskMapper.class);
        transactionManager = new FlexTransactionManager();
    }

    @BeforeEach
    void resetFixtures() {
        meters = new SimpleMeterRegistry();
        jdbc.update("DELETE FROM vue_generation_task");
        jdbc.update("DELETE FROM app");
        jdbc.update("""
                INSERT INTO app (id, userId, codeGenType, isDelete) VALUES
                (41, 7, 'vue_project', 0), (42, 7, 'vue_project', 0), (43, 7, 'vue_project', 0),
                (44, 7, 'html', 0), (45, 7, 'vue_project', 1)
                """);
    }

    @Test
    void repeatedRequestReturnsSameTaskEvenWhenCapacityIsFull() {
        VueGenerationTaskService service = service(1);
        VueGenerationTaskSubmitRequest original = request(41, "same");
        long id = service.submit(original);
        assertEquals(id, service.submit(original));
        assertError(ErrorCode.OPERATION_ERROR, () -> service.submit(
                new VueGenerationTaskSubmitRequest(41, 7, "same", "改成红色", null)));
        assertError(ErrorCode.TOO_MANY_REQUEST, () -> service.submit(request(42, "other")));

        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(PROMPT, saved.getPrompt());
        assertEquals(VueGenerationTaskStatus.QUEUED, saved.getStatus());
        assertEquals(0L, saved.getAttemptNo());
        assertBaseKind(VueGenerationTaskBaseKind.EMPTY, saved);
        assertNull(saved.getBaseTaskId());
        Integer queueSeconds = jdbc.queryForObject("""
                SELECT TIMESTAMPDIFF(SECOND, created_at, deadline_at)
                FROM vue_generation_task WHERE id = ?
                """, Integer.class, id);
        assertTrue(queueSeconds >= 115 && queueSeconds <= 120);
        assertEquals(1, taskCount());
    }

    @Test
    void defaultAdmissionKeepsTheOriginalLockedLookup() {
        var service = new VueGenerationTaskServiceImpl(mapper, transactionManager, 1, 120, meters);
        var input = request(41, "default-replay");
        assertEquals(service.submit(input), service.submit(input));
        assertEquals(1, taskCount());
        assertEquals(2, meters.get("webforge.vue.admission.quota.acquire").timer().count());
    }

    @Test
    void confirmedReplayCompletesWhileAnotherConnectionOwnsTheQuotaLock() throws Exception {
        var service = service(1);
        var request = request(41, "replay-with-held-lock");
        long original = service.submit(request);
        var quota = meters.get("webforge.vue.admission.quota.acquire").timer();
        long acquiredBefore = quota.count();
        try (var pool = Executors.newSingleThreadExecutor();
             var connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (var statement = connection.createStatement();
                 var row = statement.executeQuery("SELECT id FROM vue_task_admission WHERE id = 1 FOR UPDATE")) {
                assertTrue(row.next());
                assertEquals(original, pool.submit(() -> service.submit(request)).get(5, TimeUnit.SECONDS));
                assertEquals(acquiredBefore, quota.count());
            } finally {
                connection.rollback();
            }
        }
        assertEquals(1, taskCount());
    }

    @Test
    void bothRequestsCanMissTheProbeAndStillReturnOneTask() throws Exception {
        var gated = mock(VueGenerationTaskMapper.class, org.mockito.AdditionalAnswers.delegatesTo(mapper));
        var bothMissed = new CyclicBarrier(2);
        org.mockito.Mockito.doAnswer(call -> {
            Long id = mapper.findConfirmedReplay(call.getArgument(0), call.getArgument(1), call.getArgument(2),
                    call.getArgument(3), call.getArgument(4));
            assertNull(id);
            bothMissed.await(5, TimeUnit.SECONDS);
            return null;
        }).when(gated).findConfirmedReplay(anyLong(), anyLong(), any(), any(), any());
        var service = new VueGenerationTaskServiceImpl(gated, transactionManager, 1, 120, meters, true);
        var request = request(41, "simultaneous");
        var ids = race(() -> service.submit(request), () -> service.submit(request));
        assertEquals(ids.get(0), ids.get(1));
        assertEquals(1, taskCount());
        assertEquals(2, meters.get("webforge.vue.admission.quota.acquire").timer().count());
    }

    @Test
    void replayRechecksCurrentAppAndOriginalSubmitter() {
        var service = service(1);
        var request = request(41, "same");
        service.submit(request);
        jdbc.update("UPDATE app SET userId = 8 WHERE id = 41");
        assertError(ErrorCode.NO_AUTH_ERROR, () -> service.submit(request));
        assertError(ErrorCode.OPERATION_ERROR, () -> service.submit(
                new VueGenerationTaskSubmitRequest(41, 8, "same", PROMPT, null)));
        jdbc.update("UPDATE app SET userId = 7, codeGenType = 'VUE_PROJECT' WHERE id = 41");
        assertError(ErrorCode.PARAMS_ERROR, () -> service.submit(request));
        jdbc.update("UPDATE app SET codeGenType = 'vue_project', isDelete = 1 WHERE id = 41");
        assertError(ErrorCode.NOT_FOUND_ERROR, () -> service.submit(request));
        assertEquals(1, taskCount());
    }

    @Test
    void applicationRowLockPreventsConcurrentTasksForSameApp() throws Exception {
        VueGenerationTaskService firstService = service(4);
        VueGenerationTaskService secondService = service(4);
        List<Integer> outcomes = race(
                () -> submitOutcome(firstService, request(41, "first")),
                () -> submitOutcome(secondService, request(41, "second")));
        assertTrue(outcomes.containsAll(List.of(0, ErrorCode.OPERATION_ERROR.getCode())), outcomes::toString);
        assertEquals(1, taskCount());
    }

    @Test
    void differentAppsCanSubmitAndConcurrentAdmissionsRespectSharedCapacity() throws Exception {
        VueGenerationTaskService service = service(2);
        long firstId = service.submit(request(41, "request"));
        List<Integer> outcomes = race(
                () -> submitOutcome(service, request(42, "request")),
                () -> submitOutcome(service(2), request(43, "request")));
        assertTrue(outcomes.containsAll(List.of(0, ErrorCode.TOO_MANY_REQUEST.getCode())), outcomes::toString);
        Long otherId = jdbc.queryForObject("SELECT id FROM vue_generation_task WHERE app_id <> 41", Long.class);
        assertNotEquals(firstId, otherId);
        assertEquals(2, taskCount());
        assertEquals(1, meters.get("webforge.vue.admission").tag("outcome", "capacity").timer().count());
    }

    @Test
    void burstFromFourServiceInstancesCannotOverbookFiveSlots() throws Exception {
        var nodes = List.of(service(5), service(5), service(5), service(5));
        int requests = 24;
        var start = new CountDownLatch(1);
        var outcomes = new ArrayList<Future<Integer>>();
        for (int i = 0; i < requests; i++) {
            jdbc.update("INSERT INTO app (id, userId, codeGenType) VALUES (?, 7, 'vue_project')", 1000L + i);
        }
        try (var pool = Executors.newFixedThreadPool(requests)) {
            for (int i = 0; i < requests; i++) {
                long appId = 1000L + i;
                var node = nodes.get(i % nodes.size());
                outcomes.add(pool.submit(() -> {
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    return submitOutcome(node, request(appId, "burst"));
                }));
            }
            start.countDown();
            int accepted = 0;
            for (Future<Integer> outcome : outcomes) {
                int code = outcome.get(20, TimeUnit.SECONDS);
                if (code == 0) {
                    accepted++;
                } else {
                    assertEquals(ErrorCode.TOO_MANY_REQUEST.getCode(), code);
                }
            }
            assertEquals(5, accepted);
            assertEquals(5, taskCount());
        }
    }

    @Test
    void buildRetryAndSubmissionCompeteAcrossDifferentAppsForLastSlot() throws Exception {
        var first = service(1);
        var second = service(1);
        long id = submitAndFailBuild(first).taskId();
        var outcomes = race(() -> retryOutcome(first, id), () -> submitOutcome(second, request(42, "another")));
        assertTrue(outcomes.containsAll(List.of(0, ErrorCode.TOO_MANY_REQUEST.getCode())), outcomes::toString);
    }

    @Test
    void onlyOneDispatcherWinsAndAnAbandonedReservationCanBeRecovered() throws Exception {
        var service = service(3);
        long id = service.submit(request(41, "notification"));
        var stage = VueGenerationTaskStatus.QUEUED;
        var wins = race(() -> mapper.reserveDispatch(id, stage, 15), () -> mapper.reserveDispatch(id, stage, 15));
        assertTrue(wins.containsAll(List.of(0, 1)), wins::toString);
        assertTrue(mapper.selectQueuedTaskIds(stage, 0, 10).isEmpty());

        // 模拟拿到窗口的进程退出，并将数据库时间条件推进到窗口到期。
        jdbc.update("UPDATE vue_generation_task SET next_dispatch_at = UTC_TIMESTAMP(3) WHERE id = ?", id);
        assertEquals(List.of(id), mapper.selectQueuedTaskIds(stage, 0, 10));
        assertEquals(1, mapper.reserveDispatch(id, stage, 15));

        var claim = service.claimGeneration(id, 60).orElseThrow();
        assertTrue(service.completeGeneration(id, claim.attemptNo(), "frozen/src", 60));
        assertEquals(0, mapper.reserveDispatch(id, stage, 15));
        var build = VueGenerationTaskStatus.BUILD_QUEUED;
        assertEquals(1, mapper.reserveDispatch(id, build, 15));
        var attempt = service.claimBuild(id, 60).orElseThrow();
        assertTrue(service.failBuild(id, attempt.attemptNo(), "NPM_FAILED", "build failed"));
        assertTrue(service.retryBuild(id, 7));
        assertEquals(1, mapper.reserveDispatch(id, build, 15));

        jdbc.update("UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3), next_dispatch_at = NULL WHERE id = ?", id);
        assertEquals(0, mapper.reserveDispatch(id, build, 15));
        assertTrue(mapper.selectQueuedTaskIds(build, 0, 10).isEmpty());
    }

    @Test
    void failedSendIsSuppressedUntilAnotherPublisherCanRecover() throws Exception {
        var broker = mock(DefaultMQProducer.class);
        var props = new VueTaskMqProperties();
        var first = new VueTaskMessagePublisher(broker, mapper, new ObjectMapper(), props, meters);
        var second = new VueTaskMessagePublisher(broker, mapper, new ObjectMapper(), props, meters);
        SendResult ok = new SendResult();
        ok.setSendStatus(SendStatus.SEND_OK);
        when(broker.send(any(Message.class), anyLong())).thenThrow(new IllegalStateException("broker offline"))
                .thenReturn(ok);
        long id = service(1).submit(request(41, "broker-outage"));
        assertFalse(first.tryPublishQueuedTask(id));
        assertTrue(second.tryPublishQueuedTask(id));
        verify(broker).send(any(Message.class), anyLong());
        jdbc.update("UPDATE vue_generation_task SET next_dispatch_at = UTC_TIMESTAMP(3) WHERE id = ?", id);
        assertEquals(List.of(true, true), race(() -> first.tryPublishQueuedTask(id), () -> second.tryPublishQueuedTask(id)));
        verify(broker, times(2)).send(any(Message.class), anyLong());
        assertEquals(1, meters.get("webforge.vue.dispatch").tag("outcome", "sent").counter().count());
        assertEquals(VueGenerationTaskStatus.QUEUED, mapper.selectOneById(id).getStatus());
    }

    /** 串起真实扫描、预约、补发和领取；故障在 Producer 替身处注入，不连接 Broker。 */
    @ParameterizedTest
    @EnumSource(value = VueGenerationTaskStatus.class, names = {"QUEUED", "BUILD_QUEUED"})
    void restartedDispatcherRecoversAbandonedAndUnconfirmedSends(VueGenerationTaskStatus stage) throws Exception {
        var service = service(1);
        long id = stage == VueGenerationTaskStatus.QUEUED
                ? service.submit(request(41, "abandoned-send")) : submitAndQueueBuild(service);
        var props = new VueTaskMqProperties();
        var producer = mock(DefaultMQProducer.class);
        var messages = new ArrayList<Message>();
        when(producer.send(any(Message.class), anyLong())).thenAnswer(invocation -> {
            messages.add(invocation.getArgument(0));
            SendResult result = new SendResult();
            result.setSendStatus(messages.size() == 1 ? SendStatus.FLUSH_DISK_TIMEOUT : SendStatus.SEND_OK);
            return result;
        });
        var json = new ObjectMapper();
        var publisher = new VueTaskMessagePublisher(producer, mapper, json, props, meters);
        var scheduler = new VueTaskDispatchScheduler(mapper, publisher, props);

        // 旧进程已预约，但在发送前退出：新扫描器不能绕过尚未到期的窗口。
        assertEquals(1, mapper.reserveDispatch(id, stage, props.getRedispatchIntervalSeconds()));
        scheduler.dispatchQueuedTasks();
        assertTrue(messages.isEmpty());

        jdbc.update("UPDATE vue_generation_task SET next_dispatch_at = UTC_TIMESTAMP(3) WHERE id = ?", id);
        scheduler.dispatchQueuedTasks();
        assertEquals(1, messages.size());
        assertEquals(stage, mapper.selectOneById(id).getStatus());
        assertEquals(1, meters.get("webforge.vue.dispatch").tag("outcome", "failed").counter().count());

        // 未获成功确认不表示消息肯定没到达；窗口内不立即重发，到期后新实例仍能补发。
        scheduler.dispatchQueuedTasks();
        assertEquals(1, messages.size());
        jdbc.update("UPDATE vue_generation_task SET next_dispatch_at = UTC_TIMESTAMP(3) WHERE id = ?", id);
        var restarted = new VueTaskDispatchScheduler(mapper,
                new VueTaskMessagePublisher(producer, mapper, json, props, meters), props);
        restarted.dispatchQueuedTasks();
        assertEquals(2, messages.size());
        assertEquals(1, meters.get("webforge.vue.dispatch").tag("outcome", "sent").counter().count());
        assertEquals(stage, mapper.selectOneById(id).getStatus());

        int successfulClaims = 0;
        for (Message message : messages) {
            assertEquals(stage == VueGenerationTaskStatus.QUEUED
                    ? props.getGenerationTopic() : props.getBuildTopic(), message.getTopic());
            String messageTaskId = json.readTree(message.getBody()).get("taskId").asText();
            assertEquals(Long.toString(id), messageTaskId);
            long deliveredId = Long.parseLong(messageTaskId);
            boolean claimed = stage == VueGenerationTaskStatus.QUEUED
                    ? service.claimGeneration(deliveredId, 60).isPresent()
                    : service.claimBuild(deliveredId, 60).isPresent();
            if (claimed) {
                successfulClaims++;
            }
        }
        assertEquals(1, successfulClaims, "重复通知只能一次取得本阶段执行资格");
    }

    @Test
    void verifiesApplicationBeforeReturningOrCreatingTask() {
        VueGenerationTaskService service = service(4);
        service.submit(request(41, "private"));
        assertError(ErrorCode.NO_AUTH_ERROR, () -> service.submit(
                new VueGenerationTaskSubmitRequest(41, 8, "private", PROMPT, null)));
        assertError(ErrorCode.PARAMS_ERROR, () -> service.submit(request(44, "html")));
        assertError(ErrorCode.NOT_FOUND_ERROR, () -> service.submit(request(45, "deleted")));
        assertEquals(1, taskCount());
    }

    @Test
    void choosesLatestReadyOrAnExplicitFrozenVersion() {
        VueGenerationTaskService service = service(4);
        seedVersion(102, 41, "READY", "2026-11-06 12:00:00");
        seedVersion(101, 41, "READY", "2026-11-06 12:01:00");
        seedVersion(103, 41, "BUILD_FAILED", "2026-11-06 12:02:00");
        assertError(ErrorCode.PARAMS_ERROR, () -> service.submit(
                new VueGenerationTaskSubmitRequest(42, 7, "foreign-base", PROMPT, 103L)));

        long automatic = service.submit(new VueGenerationTaskSubmitRequest(41, 7, "auto", PROMPT, null));
        VueGenerationTask autoTask = mapper.selectOneById(automatic);
        assertBaseKind(VueGenerationTaskBaseKind.TASK, autoTask);
        assertEquals(101L, autoTask.getBaseTaskId());
        jdbc.update("UPDATE vue_generation_task SET status = 'NO_CHANGE', deadline_at = NULL WHERE id = ?", automatic);
        long explicit = service.submit(new VueGenerationTaskSubmitRequest(41, 7, "explicit", PROMPT, 103L));
        assertEquals(103L, mapper.selectOneById(explicit).getBaseTaskId());

        long initial = service.submit(new VueGenerationTaskSubmitRequest(42, 7, "initial", PROMPT, null));
        VueGenerationTask initialTask = mapper.selectOneById(initial);
        assertBaseKind(VueGenerationTaskBaseKind.EMPTY, initialTask);
        assertNull(initialTask.getBaseTaskId());
    }

    @Test
    void concurrentClaimsReturnOneCommittedClaimWithTaskDetails() throws Exception {
        VueGenerationTaskService firstService = service(4);
        VueGenerationTaskService secondService = service(4);
        seedVersion(101, 41, "READY", "2026-11-06 12:00:00");
        long id = firstService.submit(new VueGenerationTaskSubmitRequest(41, 7, "claim", PROMPT, 101L));
        List<VueGenerationTaskClaim> claims = race(
                () -> firstService.claimGeneration(id, 45),
                () -> secondService.claimGeneration(id, 45))
                .stream().flatMap(Optional::stream).toList();
        assertEquals(1, claims.size());
        VueGenerationTaskClaim claim = claims.getFirst();
        assertEquals(id, claim.taskId());
        assertEquals(1L, claim.attemptNo());
        assertEquals(41L, claim.appId());
        assertEquals(7L, claim.userId());
        assertEquals(PROMPT, claim.prompt());
        assertEquals(VueGenerationTaskBaseKind.TASK, claim.baseKind());
        assertEquals(101L, claim.baseTaskId());

        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.GENERATING, saved.getStatus());
        assertEquals(1L, saved.getAttemptNo());
        assertEquals(saved.getDeadlineAt(), claim.deadlineAt());
        assertEquals(saved.getUpdatedAt().plusSeconds(45), saved.getDeadlineAt());
        assertTrue(secondService.claimGeneration(id, 60).isEmpty());
        assertEquals(saved.getDeadlineAt(), mapper.selectOneById(id).getDeadlineAt());
    }

    @Test
    void expiredAndMissingTasksCannotBeClaimed() {
        VueGenerationTaskService service = service(4);
        long id = service.submit(request(41, "expired"));
        jdbc.update("""
                UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                WHERE id = ?
                """, id);
        assertTrue(service.claimGeneration(id, 45).isEmpty());
        assertTrue(service.claimGeneration(1L, 45).isEmpty());

        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.QUEUED, saved.getStatus());
        assertEquals(0L, saved.getAttemptNo());
        assertEquals(1, taskCount());
    }

    @Test
    void changedSourceQueuesBuildOnceAndKeepsApplicationOccupied() {
        VueGenerationTaskService service = service(4);
        VueGenerationTaskClaim claim = submitAndClaim(service);
        long id = claim.taskId();

        assertTrue(service.completeGeneration(id, claim.attemptNo(), "source/new", 60));
        assertFalse(service.completeGeneration(id, claim.attemptNo(), "source/duplicate", 90));
        assertError(ErrorCode.OPERATION_ERROR, () -> service.submit(request(41, "next")));

        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, saved.getStatus());
        assertEquals(claim.attemptNo(), saved.getAttemptNo());
        assertEquals("source/new", saved.getSourceRef());
        assertEquals(saved.getUpdatedAt().plusSeconds(60), saved.getDeadlineAt());
        assertNull(saved.getErrorCode());
        assertNull(saved.getErrorSummary());
    }

    @Test
    void noSourceChangesFinishesAndReleasesApplication() {
        VueGenerationTaskService service = service(1);
        VueGenerationTaskClaim claim = submitAndClaim(service);

        assertTrue(service.completeGenerationWithoutChanges(claim.taskId(), claim.attemptNo()));
        VueGenerationTask saved = mapper.selectOneById(claim.taskId());
        assertEquals(VueGenerationTaskStatus.NO_CHANGE, saved.getStatus());
        assertNull(saved.getDeadlineAt());
        assertNull(saved.getSourceRef());
        assertNotEquals(claim.taskId(), service.submit(request(41, "next")));
    }

    @Test
    void generationFailureStoresErrorAndReleasesApplication() {
        VueGenerationTaskService service = service(1);
        VueGenerationTaskClaim claim = submitAndClaim(service);

        assertTrue(service.failGeneration(claim.taskId(), claim.attemptNo(), "MODEL_ERROR", "模型调用失败"));
        VueGenerationTask saved = mapper.selectOneById(claim.taskId());
        assertEquals(VueGenerationTaskStatus.GEN_FAILED, saved.getStatus());
        assertEquals("MODEL_ERROR", saved.getErrorCode());
        assertEquals("模型调用失败", saved.getErrorSummary());
        assertNull(saved.getDeadlineAt());
        assertNull(saved.getSourceRef());
        assertNotEquals(claim.taskId(), service.submit(request(41, "next")));
    }

    @Test
    void wrongAttemptAndExpiredResultAreRejected() {
        VueGenerationTaskService service = service(4);
        VueGenerationTaskClaim claim = submitAndClaim(service);
        long id = claim.taskId();

        assertFalse(service.completeGeneration(id, claim.attemptNo() + 1, "source/wrong-attempt", 60));
        jdbc.update("""
                UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                WHERE id = ?
                """, id);
        assertFalse(service.failGeneration(id, claim.attemptNo(), "LATE", "结果迟到"));

        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.GENERATING, saved.getStatus());
        assertEquals(claim.attemptNo(), saved.getAttemptNo());
        assertNull(saved.getSourceRef());
        assertNull(saved.getErrorCode());
        assertNull(saved.getErrorSummary());
    }

    /** 两个执行者领取同一个构建任务，只有一个得到已提交的源码和凭证。 */
    @Test
    void concurrentBuildClaimsReturnOneClaimWithFrozenSource() throws Exception {
        VueGenerationTaskService firstService = service(4);
        VueGenerationTaskService secondService = service(4);
        long id = submitAndQueueBuild(firstService);

        List<VueBuildTaskClaim> claims = race(
                () -> firstService.claimBuild(id, 90),
                () -> secondService.claimBuild(id, 90))
                .stream().flatMap(Optional::stream).toList();
        assertEquals(1, claims.size());
        VueBuildTaskClaim claim = claims.getFirst();
        assertEquals(id, claim.taskId());
        assertEquals(2L, claim.attemptNo());
        assertEquals(41L, claim.appId());
        assertEquals("source/current", claim.sourceRef());

        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILDING, saved.getStatus());
        assertEquals(claim.attemptNo(), saved.getAttemptNo());
        assertEquals(saved.getDeadlineAt(), claim.deadlineAt());
        assertEquals(saved.getUpdatedAt().plusSeconds(90), saved.getDeadlineAt());
        assertTrue(secondService.claimBuild(id, 120).isEmpty());
        assertEquals(saved.getDeadlineAt(), mapper.selectOneById(id).getDeadlineAt());
        assertError(ErrorCode.OPERATION_ERROR, () -> firstService.submit(request(41, "while-building")));
    }

    /** 构建成功后发布本轮产物，并允许下一任务以该版本为起点。 */
    @Test
    void successfulBuildBecomesReadyOnceAndReleasesApplication() {
        VueGenerationTaskService service = service(1);
        long id = submitAndQueueBuild(service);
        VueBuildTaskClaim claim = service.claimBuild(id, 90).orElseThrow();

        assertTrue(service.completeBuild(id, claim.attemptNo(), "dist/current"));
        assertFalse(service.completeBuild(id, claim.attemptNo(), "dist/duplicate"));
        assertFalse(service.failBuild(id, claim.attemptNo(), "LATE", "旧错误回调"));
        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.READY, saved.getStatus());
        assertEquals("source/current", saved.getSourceRef());
        assertEquals("dist/current", saved.getDistRef());
        assertNull(saved.getDeadlineAt());
        assertNull(saved.getErrorCode());
        assertNull(saved.getErrorSummary());
        long nextId = service.submit(request(41, "next"));
        assertEquals(id, mapper.selectOneById(nextId).getBaseTaskId());
    }

    /** 构建失败保留冻结源码，旧成功版本继续作为默认起点。 */
    @Test
    void failedBuildKeepsSourceAndPreviousReadyVersion() {
        VueGenerationTaskService service = service(1);
        seedVersion(101, 41, "READY", "2026-11-06 12:00:00");
        long id = submitAndQueueBuild(service);
        VueBuildTaskClaim claim = service.claimBuild(id, 90).orElseThrow();

        assertTrue(service.failBuild(id, claim.attemptNo(), "NPM_FAILED", "依赖安装失败"));
        assertFalse(service.completeBuild(id, claim.attemptNo(), "dist/late"));
        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, saved.getStatus());
        assertEquals("source/current", saved.getSourceRef());
        assertNull(saved.getDistRef());
        assertNull(saved.getDeadlineAt());
        assertEquals("NPM_FAILED", saved.getErrorCode());
        assertEquals("依赖安装失败", saved.getErrorSummary());
        VueGenerationTask previous = mapper.selectOneById(101L);
        assertEquals(VueGenerationTaskStatus.READY, previous.getStatus());
        assertEquals("dist/101", previous.getDistRef());
        long nextId = service.submit(request(41, "next"));
        assertEquals(101L, mapper.selectOneById(nextId).getBaseTaskId());
    }

    /** 尝试号不匹配或构建已超时，成功和失败回调都无法推进任务。 */
    @Test
    void wrongAttemptAndExpiredBuildResultsAreRejected() {
        VueGenerationTaskService service = service(4);
        long id = submitAndQueueBuild(service);
        VueBuildTaskClaim claim = service.claimBuild(id, 90).orElseThrow();

        assertFalse(service.completeBuild(id, claim.attemptNo() - 1, "dist/wrong-attempt"));
        assertFalse(service.failBuild(id, claim.attemptNo() - 1, "OLD", "旧尝试回调"));
        jdbc.update("""
                UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                WHERE id = ?
                """, id);
        assertFalse(service.completeBuild(id, claim.attemptNo(), "dist/late"));
        assertFalse(service.failBuild(id, claim.attemptNo(), "LATE", "结果迟到"));
        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILDING, saved.getStatus());
        assertEquals(claim.attemptNo(), saved.getAttemptNo());
        assertEquals("source/current", saved.getSourceRef());
        assertNull(saved.getDistRef());
        assertNull(saved.getErrorCode());
        assertNull(saved.getErrorSummary());
    }

    /** 构建领取仅接受未过期的构建队列任务。 */
    @Test
    void expiredMissingAndWrongStageTasksCannotBeClaimedForBuild() {
        VueGenerationTaskService service = service(4);
        VueGenerationTaskClaim generation = submitAndClaim(service);
        long id = generation.taskId();
        assertTrue(service.claimBuild(id, 90).isEmpty());
        assertTrue(service.claimBuild(1L, 90).isEmpty());
        assertTrue(service.completeGeneration(id, generation.attemptNo(), "source/current", 60));
        jdbc.update("""
                UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                WHERE id = ?
                """, id);
        assertTrue(service.claimBuild(id, 90).isEmpty());
        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, saved.getStatus());
        assertEquals(generation.attemptNo(), saved.getAttemptNo());
        assertEquals("source/current", saved.getSourceRef());
    }

    /** 重试沿用同一份源码，下一次领取使用新尝试号拒绝旧结果。 */
    @Test
    void retryReusesSourceAndRejectsPreviousBuildResults() {
        VueGenerationTaskService service = service(1);
        VueBuildTaskClaim failed = submitAndFailBuild(service);
        long id = failed.taskId();

        assertTrue(service.retryBuild(id, 7));
        VueGenerationTask queued = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, queued.getStatus());
        assertEquals("source/current", queued.getSourceRef());
        assertEquals(failed.attemptNo(), queued.getAttemptNo());
        assertEquals(queued.getUpdatedAt().plusSeconds(120), queued.getDeadlineAt());
        assertNull(queued.getDistRef());
        assertNull(queued.getErrorCode());
        assertNull(queued.getErrorSummary());

        VueBuildTaskClaim retry = service.claimBuild(id, 90).orElseThrow();
        assertEquals(failed.attemptNo() + 1, retry.attemptNo());
        assertEquals(failed.sourceRef(), retry.sourceRef());
        assertFalse(service.completeBuild(id, failed.attemptNo(), "dist/old"));
        assertFalse(service.failBuild(id, failed.attemptNo(), "OLD", "旧构建结果"));
        assertTrue(service.completeBuild(id, retry.attemptNo(), "dist/retried"));
        assertEquals("dist/retried", mapper.selectOneById(id).getDistRef());
        assertEquals(1, taskCount());
        assertError(ErrorCode.OPERATION_ERROR, () -> service.retryBuild(id, 7));
    }

    /** 手工重试进入构建队列，不能误用生成队列期限；默认值相同时无法暴露该错误。 */
    @Test
    void manualBuildRetryUsesConfiguredBuildQueueTimeout() {
        var service = new VueGenerationTaskServiceImpl(mapper, transactionManager,
                1, 120, meters, false, 1, 17);
        long id = submitAndFailBuild(service).taskId();

        assertTrue(service.retryBuild(id, 7));

        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, mapper.selectOneById(id).getStatus());
        long queueSeconds = jdbc.queryForObject("""
                SELECT TIMESTAMPDIFF(SECOND, updated_at, deadline_at)
                FROM vue_generation_task WHERE id = ?
                """, Long.class, id);
        assertEquals(17L, queueSeconds, "手工构建重试必须遵守构建队列超时，而非生成队列的 120 秒");
    }

    /** 两个服务同时重试，只有一个入队，重复请求保留当前排队和执行截止时间。 */
    @Test
    void concurrentRetriesQueueOnlyOnceEvenAtCapacity() throws Exception {
        VueGenerationTaskService firstService = service(1);
        VueGenerationTaskService secondService = service(1);
        VueBuildTaskClaim failed = submitAndFailBuild(firstService);
        long id = failed.taskId();

        List<Boolean> outcomes = race(() -> firstService.retryBuild(id, 7), () -> secondService.retryBuild(id, 7));
        assertEquals(1L, outcomes.stream().filter(Boolean::booleanValue).count());
        assertEquals(1L, outcomes.stream().filter(value -> !value).count());
        VueGenerationTask queued = mapper.selectOneById(id);
        assertFalse(firstService.retryBuild(id, 7));
        assertEquals(queued.getDeadlineAt(), mapper.selectOneById(id).getDeadlineAt());

        VueBuildTaskClaim retry = firstService.claimBuild(id, 90).orElseThrow();
        assertFalse(secondService.retryBuild(id, 7));
        assertEquals(retry.deadlineAt(), mapper.selectOneById(id).getDeadlineAt());
        assertEquals(retry.attemptNo(), mapper.selectOneById(id).getAttemptNo());
        assertEquals(1, taskCount());
    }

    /** 即使新任务已经失败，旧页面也无法重新排队更早的源码版本。 */
    @Test
    void olderFailedTaskCannotBeRetriedAfterNewerTask() {
        VueGenerationTaskService service = service(2);
        VueBuildTaskClaim failed = submitAndFailBuild(service);
        long newerId = service.submit(request(41, "newer"));
        VueGenerationTaskClaim newer = service.claimGeneration(newerId, 45).orElseThrow();
        assertTrue(service.failGeneration(newerId, newer.attemptNo(), "MODEL_ERROR", "生成失败"));

        assertError(ErrorCode.OPERATION_ERROR, () -> service.retryBuild(failed.taskId(), 7));
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, mapper.selectOneById(failed.taskId()).getStatus());
        assertEquals(VueGenerationTaskStatus.GEN_FAILED, mapper.selectOneById(newerId).getStatus());
    }

    /** 重试检查当前应用所有权和全局容量，失败时原错误及源码仍可查。 */
    @Test
    void retryChecksOwnershipAndAvailableCapacity() {
        VueGenerationTaskService service = service(1);
        VueBuildTaskClaim failed = submitAndFailBuild(service);
        long id = failed.taskId();
        long otherId = service.submit(request(42, "other"));

        assertError(ErrorCode.NO_AUTH_ERROR, () -> service.retryBuild(id, 8));
        assertError(ErrorCode.TOO_MANY_REQUEST, () -> service.retryBuild(id, 7));
        VueGenerationTask unchanged = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, unchanged.getStatus());
        assertEquals("source/current", unchanged.getSourceRef());
        assertEquals("NPM_FAILED", unchanged.getErrorCode());
        assertNull(unchanged.getDeadlineAt());

        VueGenerationTaskClaim other = service.claimGeneration(otherId, 45).orElseThrow();
        assertTrue(service.completeGenerationWithoutChanges(otherId, other.attemptNo()));
        assertTrue(service.retryBuild(id, 7));
    }

    /** 重试和新提交争用同一个应用时，最终只允许一条活跃任务。 */
    @Test
    void retryAndNewSubmissionShareApplicationAdmission() throws Exception {
        VueGenerationTaskService retryService = service(4);
        VueGenerationTaskService submitService = service(4);
        VueBuildTaskClaim failed = submitAndFailBuild(retryService);

        List<Integer> outcomes = race(
                () -> retryOutcome(retryService, failed.taskId()),
                () -> submitOutcome(submitService, request(41, "newer")));
        assertTrue(outcomes.containsAll(List.of(0, ErrorCode.OPERATION_ERROR.getCode())), outcomes::toString);
        assertEquals(1L, jdbc.queryForObject("""
                SELECT COUNT(*) FROM vue_generation_task
                WHERE status IN ('QUEUED', 'GENERATING', 'BUILD_QUEUED', 'BUILDING')
                """, Long.class));
    }

    @Test
    void competingSweepersPreserveCapacityAndAnOldSnapshotCannotExpireTheReplacement() throws Exception {
        var service = service(1);
        long id = service.submit(request(41, "worker-loss"));
        var generation = service.claimGeneration(id, 120).orElseThrow();
        String source = "shared-v1/41/" + id + "/source-1/" + "a".repeat(64);
        assertTrue(service.completeGeneration(id, generation.attemptNo(), source, 120));
        var abandoned = service.claimBuild(id, 120).orElseThrow();
        jdbc.update("UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3) WHERE id = ?", id);
        var oldSnapshot = mapper.selectExpiredTasks(10);
        var changed = race(() -> service.expireTasks(10), () -> service(1).expireTasks(10));
        assertEquals(1, changed.stream().mapToInt(Integer::intValue).sum());
        var queued = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, queued.getStatus());
        assertEquals(1, queued.getBuildRecoveryCount());
        assertEquals(source, queued.getSourceRef());
        assertEquals(abandoned.attemptNo(), queued.getAttemptNo());
        assertEquals(queued.getUpdatedAt().plusSeconds(120), queued.getDeadlineAt());
        assertError(ErrorCode.TOO_MANY_REQUEST, () -> service.submit(request(42, "other")));
        assertFalse(service.completeBuild(id, abandoned.attemptNo(), "dist/late"));

        var replacement = service.claimBuild(id, 120).orElseThrow();
        assertEquals(abandoned.attemptNo() + 1, replacement.attemptNo());
        assertFalse(service.completeBuild(id, abandoned.attemptNo(), "dist/late"));
        assertFalse(service.failBuild(id, abandoned.attemptNo(), "LATE", "late worker"));
        // Give the new attempt even the same expired deadline. Its attempt number still fences the old sweep.
        jdbc.update("UPDATE vue_generation_task SET deadline_at = ? WHERE id = ?", oldSnapshot.getFirst().deadlineAt(), id);
        assertEquals(0, mapper.requeueExpiredBuilds(oldSnapshot, 3, 120));
        assertEquals(0, mapper.expireTasks(oldSnapshot));
        assertEquals(1, service.expireTasks(10));
        var failed = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, failed.getStatus());
        assertEquals("BUILD_TIMEOUT", failed.getErrorCode());
        assertEquals(1, failed.getBuildRecoveryCount());
        assertTrue(service.retryBuild(id, 7));
        assertEquals(1, mapper.selectOneById(id).getBuildRecoveryCount());
        assertEquals(1, meters.get("webforge.vue.build.recoveries").counter().count());
    }

    @Test
    void sameWorkerSessionReadsTheCurrentBuildClaimBeforePublication() {
        var service = service(1);
        long id = service.submit(request(41, "fresh-build-claim"));
        var generation = service.claimGeneration(id, 120).orElseThrow();
        assertTrue(service.completeGeneration(id, generation.attemptNo(), "source/local", 120));
        var held = service.claimBuild(id, 120).orElseThrow();
        try (var session = sqlSessions.openSession(true)) {
            var worker = session.getMapper(VueGenerationTaskMapper.class);
            assertEquals(held, worker.selectLiveBuildClaim(id));
            jdbc.update("UPDATE vue_generation_task SET deadline_at=UTC_TIMESTAMP(3) WHERE id=?", id);
            assertNull(worker.selectLiveBuildClaim(id));
            assertEquals(1, service.expireTasks(10));
            assertNull(worker.selectLiveBuildClaim(id));
        }
    }

    @Test
    void disabledRecoveryAndInvalidSourceScopeExpireNormally() {
        seedExpiredTask(101, "BUILDING");
        String ref = "shared-v1/42/101/source-1/" + "b".repeat(64);
        jdbc.update("UPDATE vue_generation_task SET source_ref=? WHERE id=101", ref);
        var disabled = new VueGenerationTaskServiceImpl(mapper, transactionManager, 128, 120, meters, false, 0, 90);
        assertEquals(1, disabled.expireTasks(10));
        seedExpiredTask(102, "BUILDING");
        jdbc.update("UPDATE vue_generation_task SET source_ref=? WHERE id=102", ref);
        assertEquals(1, service(1).expireTasks(10));
        for (long id : List.of(101L, 102L)) {
            var failed = mapper.selectOneById(id);
            assertEquals("BUILD_TIMEOUT", failed.getErrorCode());
            assertEquals(0, failed.getBuildRecoveryCount());
        }
    }

    @Test
    void configuredRecoveryBudgetAndBuildQueueDeadlineApplyToEveryReplacement() {
        var service = new VueGenerationTaskServiceImpl(mapper, transactionManager, 4, 120, meters, false, 2, 19);
        seedExpiredTask(101, "BUILDING");
        jdbc.update("UPDATE vue_generation_task SET source_ref=?, attempt_no=2 WHERE id=101", "shared-v1/42/101/source-1/" + "c".repeat(64));
        for (int expectedCount = 1; expectedCount <= 2; expectedCount++) {
            assertEquals(1, service.expireTasks(10));
            var row = mapper.selectOneById(101L);
            assertEquals(expectedCount, row.getBuildRecoveryCount());
            assertEquals(row.getUpdatedAt().plusSeconds(19), row.getDeadlineAt());
            var held = service.claimBuild(101, 60).orElseThrow();
            assertEquals(2L + expectedCount, held.attemptNo());
            jdbc.update("UPDATE vue_generation_task SET deadline_at=UTC_TIMESTAMP(3) WHERE id=101");
        }
        assertEquals(1, service.expireTasks(10));
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, mapper.selectOneById(101L).getStatus());
        assertEquals(2, mapper.selectOneById(101L).getBuildRecoveryCount());
        assertEquals(2, meters.get("webforge.vue.build.recoveries").counter().count());
    }

    @Test
    void migrationPreservesExistingTaskRowsAndInitializesTheirRecoveryBudget() throws Exception {
        // A connection-local table shadows the suite table only while replaying the actual migration.
        try (var connection = jdbc.getDataSource().getConnection(); var sql = connection.createStatement()) {
            sql.execute("""
                    CREATE TEMPORARY TABLE vue_generation_task
                    (id BIGINT PRIMARY KEY, status VARCHAR(16), attempt_no INT, source_ref VARCHAR(1024))
                    """);
            sql.executeUpdate("""
                    INSERT INTO vue_generation_task VALUES (1,'BUILDING',2,'source/a'),(2,'READY',5,'source/b')
                    """);
            var migration = new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
                    new org.springframework.core.io.FileSystemResource("sql/004_vue_build_recovery.sql"));
            migration.setSqlScriptEncoding("UTF-8");
            migration.populate(connection);
            try (var rows = sql.executeQuery("SELECT * FROM vue_generation_task ORDER BY id")) {
                for (int id = 1; id <= 2; id++) {
                    assertTrue(rows.next());
                    assertEquals(id, rows.getLong("id"));
                    assertEquals(id == 1 ? "BUILDING" : "READY", rows.getString("status"));
                    assertEquals(id == 1 ? 2 : 5, rows.getInt("attempt_no"));
                    assertEquals(id == 1 ? "source/a" : "source/b", rows.getString("source_ref"));
                    assertEquals(0, rows.getInt("build_recovery_count"));
                    assertFalse(rows.wasNull());
                }
                assertFalse(rows.next());
            }
        }
    }

    /** 四种阶段分别记录超时原因，重复收尾不会再次修改已经结束的任务。 */
    @Test
    void expirationRecordsOriginalStageAndPreservesFrozenSource() {
        VueGenerationTaskService service = service(8);
        List<String> statuses = List.of("QUEUED", "GENERATING", "BUILD_QUEUED", "BUILDING");
        List<String> codes = List.of("GENERATION_QUEUE_TIMEOUT", "GENERATION_TIMEOUT",
                "BUILD_QUEUE_TIMEOUT", "BUILD_TIMEOUT");
        List<String> summaries = List.of("生成排队超时", "生成执行超时", "构建排队超时", "构建执行超时");
        for (int index = 0; index < statuses.size(); index++) {
            seedExpiredTask(101 + index, statuses.get(index));
        }

        assertEquals(4, service.expireTasks(10));
        assertEquals(0, service.expireTasks(10));
        for (int index = 0; index < statuses.size(); index++) {
            VueGenerationTask saved = mapper.selectOneById(101L + index);
            assertEquals(index < 2 ? VueGenerationTaskStatus.GEN_FAILED : VueGenerationTaskStatus.BUILD_FAILED,
                    saved.getStatus());
            assertEquals(codes.get(index), saved.getErrorCode());
            assertEquals(summaries.get(index), saved.getErrorSummary());
            assertNull(saved.getDeadlineAt());
            assertEquals(0L, saved.getAttemptNo());
            assertEquals(index < 2 ? null : "source/" + (101 + index), saved.getSourceRef());
        }
    }

    /** 批次严格限制处理数量，截止时间相同时优先处理较早的任务 ID。 */
    @Test
    void expirationRespectsBatchLimitAndRejectsInvalidSize() {
        VueGenerationTaskService service = service(4);
        seedExpiredTask(101, "QUEUED");
        seedExpiredTask(102, "QUEUED");
        seedExpiredTask(103, "QUEUED");
        assertError(ErrorCode.PARAMS_ERROR, () -> service.expireTasks(0));
        assertEquals(2, service.expireTasks(2));
        assertEquals(VueGenerationTaskStatus.GEN_FAILED, mapper.selectOneById(101L).getStatus());
        assertEquals(VueGenerationTaskStatus.GEN_FAILED, mapper.selectOneById(102L).getStatus());
        assertEquals(VueGenerationTaskStatus.QUEUED, mapper.selectOneById(103L).getStatus());
        assertEquals(1, service.expireTasks(2));
        assertEquals(0, service.expireTasks(2));
    }

    /** 正常构建完成和扫描同时发生时，只收尾另外一条过期任务。 */
    @Test
    void expirationDoesNotReplaceSuccessfulBuild() throws Exception {
        VueGenerationTaskService service = service(4);
        long id = submitAndQueueBuild(service);
        VueBuildTaskClaim claim = service.claimBuild(id, 90).orElseThrow();
        seedExpiredTask(101, "QUEUED");

        List<Integer> outcomes = race(
                () -> service.completeBuild(id, claim.attemptNo(), "dist/current") ? 1 : 0,
                () -> service.expireTasks(10));
        assertEquals(List.of(1, 1), outcomes);
        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.READY, saved.getStatus());
        assertEquals("dist/current", saved.getDistRef());
        assertNull(saved.getErrorCode());
        assertEquals(0, service.expireTasks(10));
    }

    /** 构建已过期时，迟到结果被拒绝，收尾释放的名额可用于下一次提交。 */
    @Test
    void expirationWinsAgainstLateBuildResultAndReleasesCapacity() throws Exception {
        VueGenerationTaskService service = service(1);
        long id = submitAndQueueBuild(service);
        VueBuildTaskClaim claim = service.claimBuild(id, 90).orElseThrow();
        jdbc.update("""
                UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                WHERE id = ?
                """, id);
        List<Integer> outcomes = race(
                () -> service.completeBuild(id, claim.attemptNo(), "dist/late") ? 1 : 0,
                () -> service.expireTasks(10));
        assertEquals(List.of(0, 1), outcomes);
        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, saved.getStatus());
        assertEquals("BUILD_TIMEOUT", saved.getErrorCode());
        assertEquals("source/current", saved.getSourceRef());
        assertNull(saved.getDistRef());
        assertNotEquals(id, service.submit(request(41, "after-timeout")));
    }

    /** 刚重试的任务拥有新的排队截止时间，同时扫描不会再按旧失败记录收尾。 */
    @Test
    void expirationDoesNotAffectNewlyRetriedBuild() throws Exception {
        VueGenerationTaskService service = service(1);
        VueBuildTaskClaim failed = submitAndFailBuild(service);
        List<Integer> outcomes = race(
                () -> service.retryBuild(failed.taskId(), 7) ? 1 : 0,
                () -> service.expireTasks(10));
        assertEquals(List.of(1, 0), outcomes);
        VueGenerationTask saved = mapper.selectOneById(failed.taskId());
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, saved.getStatus());
        assertEquals(saved.getUpdatedAt().plusSeconds(120), saved.getDeadlineAt());
        assertEquals(failed.sourceRef(), saved.getSourceRef());
        assertNull(saved.getErrorCode());
    }

    /** 已选出的过期 ID 在任务重新排队后失效，批量更新仍会检查新的截止时间。 */
    @Test
    void staleExpirationCandidateCannotAffectRetriedBuild() {
        VueGenerationTaskService service = service(1);
        long id = submitAndQueueBuild(service);
        VueBuildTaskClaim claim = service.claimBuild(id, 90).orElseThrow();
        jdbc.update("""
                UPDATE vue_generation_task SET deadline_at = UTC_TIMESTAMP(3) - INTERVAL 1 SECOND
                WHERE id = ?
                """, id);
        var staleCandidates = mapper.selectExpiredTasks(10);
        assertEquals(1, staleCandidates.size());
        assertEquals(id, staleCandidates.getFirst().id());
        assertEquals(1, service.expireTasks(10));
        assertTrue(service.retryBuild(id, 7));
        assertEquals(0, mapper.expireTasks(staleCandidates));
        VueGenerationTask saved = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, saved.getStatus());
        assertEquals(saved.getUpdatedAt().plusSeconds(120), saved.getDeadlineAt());
        assertEquals(claim.attemptNo(), saved.getAttemptNo());
        assertEquals(claim.sourceRef(), saved.getSourceRef());
        assertNull(saved.getErrorCode());
    }

    /** 同阶段同尝试重新排队后，即使再次过期，旧快照也不能越过 deadline 版本条件。 */
    @Test
    void oldQueueSnapshotCannotExpireARetriedQueueWithTheSameAttempt() {
        var service = service(1);
        long id = submitAndQueueBuild(service);
        jdbc.update("UPDATE vue_generation_task SET deadline_at=UTC_TIMESTAMP(3)-INTERVAL 10 SECOND WHERE id=?", id);
        var oldSnapshot = mapper.selectExpiredTasks(10);
        assertEquals(1, oldSnapshot.size());
        var observed = oldSnapshot.getFirst();
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, observed.status());
        assertEquals(1, service.expireTasks(10));
        assertTrue(service.retryBuild(id, 7));
        var retried = mapper.selectOneById(id);
        assertEquals(observed.status(), retried.getStatus());
        assertEquals(observed.attemptNo(), retried.getAttemptNo());

        // 新队列也设为已过期，只留下 deadline 版本不同这一项差异。
        jdbc.update("UPDATE vue_generation_task SET deadline_at=? WHERE id=?", observed.deadlineAt().plusSeconds(1), id);
        assertEquals(0, mapper.expireTasks(oldSnapshot));
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, mapper.selectOneById(id).getStatus());
        assertEquals(1, service.expireTasks(10), "新扫描可以处理当前过期队列");
        assertEquals("BUILD_QUEUE_TIMEOUT", mapper.selectOneById(id).getErrorCode());
    }

    /** 重排已提交、失败收尾批次异常时，下轮只处理剩余候选，不重复消耗恢复次数。 */
    @Test
    void committedRecoverySurvivesFailureInTheSeparateExpirationBatch() {
        var service = service(2);
        long buildId = service.submit(request(41, "partial-recovery"));
        var generation = service.claimGeneration(buildId, 60).orElseThrow();
        String source = "shared-v1/41/" + buildId + "/source-1/" + "d".repeat(64);
        assertTrue(service.completeGeneration(buildId, generation.attemptNo(), source, 120));
        var abandoned = service.claimBuild(buildId, 60).orElseThrow();
        long queueId = service.submit(request(42, "partial-expiration"));
        jdbc.update("UPDATE vue_generation_task SET deadline_at=UTC_TIMESTAMP(3) WHERE id IN (?, ?)", buildId, queueId);

        var failingMapper = mock(VueGenerationTaskMapper.class, org.mockito.AdditionalAnswers.delegatesTo(mapper));
        org.mockito.Mockito.doThrow(new IllegalStateException("injected expiration batch failure"))
                .when(failingMapper).expireTasks(org.mockito.ArgumentMatchers.anyList());
        var interrupted = new VueGenerationTaskServiceImpl(failingMapper, transactionManager,
                2, 120, meters, false, 1, 120);
        assertThrows(IllegalStateException.class, () -> interrupted.expireTasks(10));

        var recovered = mapper.selectOneById(buildId);
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, recovered.getStatus());
        assertEquals(1, recovered.getBuildRecoveryCount());
        assertEquals(abandoned.attemptNo(), recovered.getAttemptNo());
        assertEquals(source, recovered.getSourceRef());
        assertEquals(VueGenerationTaskStatus.QUEUED, mapper.selectOneById(queueId).getStatus());

        assertEquals(1, service.expireTasks(10));
        assertEquals(VueGenerationTaskStatus.GEN_FAILED, mapper.selectOneById(queueId).getStatus());
        assertEquals("GENERATION_QUEUE_TIMEOUT", mapper.selectOneById(queueId).getErrorCode());
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, mapper.selectOneById(buildId).getStatus());
        assertEquals(1, mapper.selectOneById(buildId).getBuildRecoveryCount());
        assertEquals(0, service.expireTasks(10));
        assertEquals(1, meters.get("webforge.vue.build.recoveries").counter().count());
    }

    /** 指定任务返回错误和时间信息，页面使用旧成功任务 ID 恢复预览。 */
    @Test
    void specificTaskProgressIncludesFailureAndPreviousReadyVersion() {
        VueGenerationTaskService service = service(4);
        seedVersion(101, 41, "READY", "2026-11-06 12:00:00");
        VueBuildTaskClaim failed = submitAndFailBuild(service);

        VueTaskProgressVO progress = service.getTask(failed.taskId(), 7);
        VueGenerationTask saved = mapper.selectOneById(failed.taskId());
        assertEquals(failed.taskId(), progress.taskId());
        assertEquals(41L, progress.appId());
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, progress.status());
        assertEquals(failed.attemptNo(), progress.attemptNo());
        assertNull(progress.deadlineAt());
        assertEquals("NPM_FAILED", progress.errorCode());
        assertEquals("依赖安装失败", progress.errorSummary());
        assertEquals(saved.getCreatedAt(), progress.createdAt());
        assertEquals(saved.getUpdatedAt(), progress.updatedAt());
        assertEquals(101L, progress.latestReadyTaskId());

        var json = new JsonConfig().jacksonObjectMapper(new Jackson2ObjectMapperBuilder()).valueToTree(progress);
        assertEquals(Long.toString(failed.taskId()), json.get("taskId").textValue());
        assertFalse(json.has("sourceRef"));
        assertFalse(json.has("distRef"));
        assertFalse(json.has("prompt"));
        assertFalse(json.has("requestHash"));
    }

    /** 最新任务按创建时间排序，失败任务与最近成功版本分别查询。 */
    @Test
    void latestTaskProgressUsesCreatedTimeAndLatestReadyVersion() {
        VueGenerationTaskService service = service(4);
        seedVersion(102, 41, "READY", "2026-11-06 12:00:00");
        seedVersion(101, 41, "BUILD_FAILED", "2026-11-06 12:01:00");

        VueTaskProgressVO latest = service.getLatestTask(41, 7).orElseThrow();
        assertEquals(101L, latest.taskId());
        assertEquals(VueGenerationTaskStatus.BUILD_FAILED, latest.status());
        assertEquals(102L, latest.latestReadyTaskId());
        assertEquals(102L, service.getTask(102, 7).taskId());
        assertEquals(102L, service.getTask(102, 7).latestReadyTaskId());

        jdbc.update("UPDATE vue_generation_task SET status = 'READY', dist_ref = 'dist/new' WHERE id = 101");
        assertEquals(101L, service.getLatestTask(41, 7).orElseThrow().latestReadyTaskId());

        long queued = service.submit(new VueGenerationTaskSubmitRequest(41, 7, "resume-prompt", "未完成的提示词", null));
        assertEquals("未完成的提示词", service.getTask(queued, 7).prompt());
    }

    /** 应用存在且属于当前用户，尚无任务时明确返回空结果。 */
    @Test
    void applicationWithoutTasksReturnsEmptyProgress() {
        VueGenerationTaskService service = service(4);
        assertTrue(service.getLatestTask(41, 7).isEmpty());
        assertEquals(0, taskCount());
    }

    /** 查询校验当前应用归属，任务缺失、应用删除和类型不符均返回业务错误。 */
    @Test
    void progressQueriesCheckOwnershipAndApplicationAvailability() {
        VueGenerationTaskService service = service(4);
        seedVersion(101, 41, "READY", "2026-11-06 12:00:00");
        seedVersion(102, 45, "READY", "2026-11-06 12:00:00");
        assertError(ErrorCode.NO_AUTH_ERROR, () -> service.getTask(101, 8));
        assertError(ErrorCode.NO_AUTH_ERROR, () -> service.getLatestTask(41, 8));
        assertError(ErrorCode.NOT_FOUND_ERROR, () -> service.getTask(1, 7));
        assertError(ErrorCode.NOT_FOUND_ERROR, () -> service.getTask(102, 7));
        assertError(ErrorCode.NOT_FOUND_ERROR, () -> service.getLatestTask(45, 7));
        assertError(ErrorCode.NOT_FOUND_ERROR, () -> service.getLatestTask(1, 7));
        assertError(ErrorCode.PARAMS_ERROR, () -> service.getLatestTask(44, 7));
        assertError(ErrorCode.PARAMS_ERROR, () -> service.getTask(0, 7));
        assertError(ErrorCode.PARAMS_ERROR, () -> service.getLatestTask(41, 0));
    }

    /** 生成中的任务返回当前凭证信息，首次生成尚无可用预览版本。 */
    @Test
    void activeTaskProgressReportsDeadlineWithoutReadyVersion() {
        VueGenerationTaskService service = service(4);
        VueGenerationTaskClaim claim = submitAndClaim(service);
        VueTaskProgressVO latest = service.getLatestTask(41, 7).orElseThrow();
        assertEquals(claim.taskId(), latest.taskId());
        assertEquals(VueGenerationTaskStatus.GENERATING, latest.status());
        assertEquals(claim.attemptNo(), latest.attemptNo());
        assertEquals(claim.deadlineAt(), latest.deadlineAt());
        assertNull(latest.latestReadyTaskId());
        assertEquals(latest, service.getTask(claim.taskId(), 7));
    }

    /** 直接准备已过期的各阶段记录，便于精确验证批次顺序和状态分支。 */
    private static void seedExpiredTask(long id, String status) {
        jdbc.update("""
                INSERT INTO vue_generation_task
                (id, app_id, user_id, request_id, request_hash, prompt, base_kind, status, source_ref, deadline_at)
                VALUES (?, 42, 7, ?, SHA2('expired', 256), 'expired', 'EMPTY', ?, ?, '2020-01-01 00:00:00')
                """, id, "expired-" + id, status, status.startsWith("BUILD") ? "source/" + id : null);
    }

    /** 为重试测试准备一个真实走过生成和构建领取的失败任务。 */
    private static VueBuildTaskClaim submitAndFailBuild(VueGenerationTaskService service) {
        long id = submitAndQueueBuild(service);
        VueBuildTaskClaim claim = service.claimBuild(id, 90).orElseThrow();
        assertTrue(service.failBuild(id, claim.attemptNo(), "NPM_FAILED", "依赖安装失败"));
        return claim;
    }

    /** 把重试的业务异常转成结果码，用于并发结果断言。 */
    private static int retryOutcome(VueGenerationTaskService service, long taskId) {
        try {
            assertTrue(service.retryBuild(taskId, 7));
            return 0;
        } catch (BusinessException exception) {
            return exception.getCode();
        }
    }

    /** 模拟生成完成，为构建测试准备已冻结的源码。 */
    private static long submitAndQueueBuild(VueGenerationTaskService service) {
        VueGenerationTaskClaim claim = submitAndClaim(service);
        assertTrue(service.completeGeneration(claim.taskId(), claim.attemptNo(), "source/current", 60));
        return claim.taskId();
    }

    private static void assertBaseKind(VueGenerationTaskBaseKind expected, VueGenerationTask task) {
        assertEquals(expected, task.getBaseKind());
        assertEquals(expected.name(), jdbc.queryForObject(
                "SELECT base_kind FROM vue_generation_task WHERE id = ?", String.class, task.getId()));
    }

    private static void seedVersion(long id, long appId, String status, String createdAt) {
        jdbc.update("""
                INSERT INTO vue_generation_task
                (id, app_id, user_id, request_id, request_hash, prompt, base_kind, status, source_ref, dist_ref, created_at)
                VALUES (?, ?, 7, ?, SHA2('fixture', 256), 'fixture', 'EMPTY', ?, ?, ?, ?)
                """, id, appId, "fixture-" + id, status, "source/" + id,
                status.equals("READY") ? "dist/" + id : null, createdAt);
    }

    private static VueGenerationTaskService service(int capacity) {
        return new VueGenerationTaskServiceImpl(mapper, transactionManager, capacity, 120, meters, true);
    }

    private static VueGenerationTaskSubmitRequest request(long appId, String requestId) {
        return new VueGenerationTaskSubmitRequest(appId, 7, requestId, PROMPT, null);
    }

    private static VueGenerationTaskClaim submitAndClaim(VueGenerationTaskService service) {
        long id = service.submit(request(41, "generation"));
        return service.claimGeneration(id, 45).orElseThrow();
    }

    private static void assertError(ErrorCode expected, Runnable action) {
        assertEquals(expected.getCode(), assertThrows(BusinessException.class, action::run).getCode());
    }

    private static int submitOutcome(VueGenerationTaskService service, VueGenerationTaskSubmitRequest request) {
        try {
            service.submit(request);
            return 0;
        } catch (BusinessException exception) {
            return exception.getCode();
        }
    }

    private static <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<T> left = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return first.call();
            });
            Future<T> right = executor.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                return second.call();
            });
            return List.of(left.get(10, TimeUnit.SECONDS), right.get(10, TimeUnit.SECONDS));
        }
    }

    private static long taskCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM vue_generation_task", Long.class);
    }
}
