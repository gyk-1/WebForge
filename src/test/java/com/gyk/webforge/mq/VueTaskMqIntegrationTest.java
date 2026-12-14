package com.gyk.webforge.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gyk.webforge.config.JsonConfig;
import com.gyk.webforge.config.VueTaskMqConfig;
import com.gyk.webforge.config.VueTaskMqProperties;
import com.gyk.webforge.config.VueTaskSchedulingConfig;
import com.gyk.webforge.controller.VueTaskController;
import com.gyk.webforge.controller.VueTaskPreviewController;
import com.gyk.webforge.core.AiCodeGeneratorFacade;
import com.gyk.webforge.core.builder.VueProjectBuilder;
import com.gyk.webforge.core.coordinator.VueBuildCoordinator;
import com.gyk.webforge.core.coordinator.VueGenerationCoordinator;
import com.gyk.webforge.exception.GlobalExceptionHandler;
import com.gyk.webforge.mapper.ChatHistoryMapper;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskClaim;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskSubmitRequest;
import com.gyk.webforge.model.dto.vuetask.VueTaskStreamResult;
import com.gyk.webforge.model.entity.User;
import com.gyk.webforge.model.entity.VueGenerationTask;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.schedule.VueTaskDispatchScheduler;
import com.gyk.webforge.service.*;
import com.gyk.webforge.service.impl.*;
import com.mybatisflex.spring.FlexSqlSessionFactoryBean;
import com.mybatisflex.spring.FlexTransactionManager;
import org.apache.rocketmq.client.producer.DefaultMQProducer;
import org.apache.rocketmq.common.message.Message;
import org.apache.rocketmq.common.message.MessageExt;
import org.apache.rocketmq.common.message.MessageConst;
import org.mockito.ArgumentCaptor;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import com.gyk.webforge.support.VueTaskTestSchema;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.http.MediaType;
import org.springframework.http.converter.ResourceHttpMessageConverter;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.support.TestPropertySourceUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import reactor.core.publisher.Mono;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 使用独立 MySQL、真实 RocketMQ 和 npm，只替换付费模型调用与登录身份。 */
@EnabledIfEnvironmentVariable(named = "VUE_TASK_TEST_MYSQL_URL",
        matches = "jdbc:mysql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/web_forge_vue_task_test_[a-f0-9]+(?:\\?.*)?")
@EnabledIf("hasTestBroker")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@org.junit.jupiter.api.Tag("external-service")
class VueTaskMqIntegrationTest {
    @TempDir
    static Path storage;
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private VueTestRocketMq nativeBroker;

    static boolean hasTestBroker() {
        String home = System.getenv("VUE_MQ_TEST_HOME");
        return (home != null && !home.isBlank()) || "127.0.0.1:9876".equals(System.getenv("VUE_MQ_TEST_NAMESERVER"));
    }

    private AnnotationConfigApplicationContext context;
    private JdbcTemplate jdbc;
    private VueGenerationTaskMapper mapper;
    private VueGenerationTaskService tasks;
    private VueTaskWorkspaceService sources;
    private Path artifactRoot;
    private VueTaskMessagePublisher publisher;
    private VueTaskDispatchScheduler dispatcher;
    private DefaultMQProducer producer;
    private VueTaskMqProperties properties;
    private VueGenerationTaskConsumer generationListener;
    private VueBuildTaskConsumer buildListener;
    private MockMvc mvc;
    private final ObjectMapper json = new JsonConfig().jacksonObjectMapper(Jackson2ObjectMapperBuilder.json());
    private final AtomicInteger generationCalls = new AtomicInteger();
    private final AtomicInteger buildCalls = new AtomicInteger();
    private final AtomicBoolean failNextBuild = new AtomicBoolean();
    private final AtomicReference<CountDownLatch> generationGate = new AtomicReference<>();

    /** 仅在显式指定的临时库建表，让 Spring 实际启动和关闭原生 MQ 客户端。 */
    @BeforeAll
    void startClientsAndDatabase() throws Exception {
        var dataSource = new DriverManagerDataSource(System.getenv("VUE_TASK_TEST_MYSQL_URL"),
                System.getenv("VUE_TASK_TEST_MYSQL_USER"), System.getenv("VUE_TASK_TEST_MYSQL_PASSWORD"));
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS app (id BIGINT PRIMARY KEY, userId BIGINT NOT NULL,
                    codeGenType VARCHAR(64) NOT NULL, isDelete TINYINT NOT NULL DEFAULT 0) ENGINE=InnoDB
                """);
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS chat_history (id BIGINT PRIMARY KEY, message TEXT NOT NULL,
                    messageType VARCHAR(32) NOT NULL, appId BIGINT NOT NULL, userId BIGINT NOT NULL,
                    createTime DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                    updateTime DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                    isDelete TINYINT NOT NULL DEFAULT 0) ENGINE=InnoDB
                """);
        VueTaskTestSchema.initialize(dataSource);
        var factory = new FlexSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new ClassPathResource("mapper/VueGenerationTaskMapper.xml"));
        var sessionFactory = factory.getObject();
        sessionFactory.getConfiguration().addMapper(ChatHistoryMapper.class);
        var session = new SqlSessionTemplate(sessionFactory);
        mapper = session.getMapper(VueGenerationTaskMapper.class);
        var transactions = new FlexTransactionManager();
        tasks = new VueGenerationTaskServiceImpl(mapper, transactions, 128, 120, new SimpleMeterRegistry());
        artifactRoot = Files.createDirectory(storage.resolve("artifacts"));
        var artifacts = new VueSharedArtifacts(artifactRoot.toString());
        sources = new VueTaskWorkspaceServiceImpl(mapper, storage.toString(), artifacts);
        var buildWorkspace = new VueBuildWorkspaceServiceImpl(mapper, sources, storage.resolve("online-builder").toString(), artifacts);
        var history = new ChatHistoryServiceImpl();
        ReflectionTestUtils.setField(history, "mapper", session.getMapper(ChatHistoryMapper.class));

        AiCodeGeneratorFacade generator = mock(AiCodeGeneratorFacade.class);
        when(generator.generateVueTaskCodeStream(any(), any(), any())).thenAnswer(invocation -> Mono.fromCallable(() -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            generationCalls.incrementAndGet();
            CountDownLatch gate = generationGate.get();
            if (gate != null) {
                assertTrue(gate.await(20, TimeUnit.SECONDS), "测试未释放模型调用");
            }
            VueGenerationTaskClaim claim = invocation.getArgument(0);
            Path project = invocation.getArgument(1);
            assertTrue(Files.isDirectory(project), "生成消费者应由协调器先准备目录");
            Files.writeString(project.resolve("App.vue"), "<template>task-" + claim.taskId() + "</template>");
            Files.writeString(project.resolve("package.json"), json.writeValueAsString(Map.of(
                    "name", "vue-mq-integration", "version", "1.0.0", "scripts", Map.of("build", "node build.cjs"))));
            Files.writeString(project.resolve("build.cjs"), """
                    const fs=require('fs');fs.mkdirSync('dist/assets',{recursive:true});
                    fs.writeFileSync('dist/index.html','<html><head><link rel="stylesheet" href="./assets/main.css"></head><body>MQ-ready<script src="./assets/main.js"></script></body></html>');
                    fs.writeFileSync('dist/assets/main.js','console.log("MQ-ready")');
                    fs.writeFileSync('dist/assets/main.css','body{color:blue}');
                    const path=require('path');
                    fs.writeFileSync('dist/attempt.txt',path.basename(path.dirname(process.cwd())));
                    """);
            Consumer<VueTaskStreamResult> summary = invocation.getArgument(2);
            summary.accept(new VueTaskStreamResult("已生成作品集", true, false));
            return "已生成作品集";
        }).subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic()).flux().startWith("开始准备源码"));
        VueProjectBuilder builder = spy(new VueProjectBuilder());
        doAnswer(invocation -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            buildCalls.incrementAndGet();
            if (failNextBuild.getAndSet(false)) {
                return new VueProjectBuilder.BuildResult(false, "测试第一次编译失败");
            }
            return invocation.callRealMethod();
        }).when(builder).buildProject(anyString(), any());
        var events = new LocalVueTaskEventService();
        var generationProxy = new ProxyFactory(new VueGenerationCoordinator(tasks, sources, generator,
                history, events, transactions, 60, 120));
        generationProxy.setProxyTargetClass(true);
        generationProxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
        var generation = (VueGenerationCoordinator) generationProxy.getProxy();
        var buildProxy = new ProxyFactory(new VueBuildCoordinator(tasks, buildWorkspace, builder, 60));
        buildProxy.setProxyTargetClass(true);
        buildProxy.addAdvice(new TransactionInterceptor(transactions, new AnnotationTransactionAttributeSource()));
        var build = (VueBuildCoordinator) buildProxy.getProxy();

        context = new AnnotationConfigApplicationContext();
        String suffix = System.getenv("VUE_MQ_TEST_SUFFIX");
        assertNotNull(suffix);
        assertTrue(suffix.matches("[a-f0-9]{12}"), "MQ 测试组必须使用独立随机后缀");
        String nameServer = System.getenv("VUE_MQ_TEST_NAMESERVER");
        String home = System.getenv("VUE_MQ_TEST_HOME");
        if (home != null && !home.isBlank()) {
            nativeBroker = new VueTestRocketMq(Path.of(home), storage.resolve("mq-runtime"));
            nativeBroker.start(suffix);
            nameServer = nativeBroker.address();
        }
        TestPropertySourceUtils.addInlinedPropertiesToEnvironment(context,
                "web-forge.vue-task.mq.enabled=true", "web-forge.vue-task.timeout-sweep.enabled=true",
                "web-forge.vue-task.mq.name-server=" + nameServer,
                "web-forge.vue-task.mq.producer-group=vue_it_producer_" + suffix,
                "web-forge.vue-task.mq.generation-group=vue_it_generation_" + suffix,
                "web-forge.vue-task.mq.build-group=vue_it_build_" + suffix,
                "web-forge.vue-task.mq.generation-topic=VueItGeneration_" + suffix,
                "web-forge.vue-task.mq.build-topic=VueItBuild_" + suffix,
                "web-forge.vue-task.mq.dispatch-fixed-delay-ms=3600000",
                "web-forge.vue-task.timeout-sweep.fixed-delay-ms=3600000",
                "web-forge.vue-task.generation-timeout-seconds=60",
                "web-forge.vue-task.build-timeout-seconds=60");
        context.registerBean(MeterRegistry.class, () -> meters);
        context.registerBean(VueGenerationTaskService.class, () -> tasks);
        context.registerBean(VueTaskMessagePublisher.class, () -> spy(new VueTaskMessagePublisher(
                context.getBean(DefaultMQProducer.class), mapper, json, context.getBean(VueTaskMqProperties.class),
                new SimpleMeterRegistry())));
        context.registerBean(VueGenerationTaskConsumer.class, () -> spy(new VueGenerationTaskConsumer(
                generation, context.getBean(VueTaskMessagePublisher.class), json)));
        context.registerBean(VueBuildTaskConsumer.class, () -> spy(new VueBuildTaskConsumer(build, json)));
        context.registerBean(VueTaskDispatchScheduler.class, () -> new VueTaskDispatchScheduler(mapper,
                context.getBean(VueTaskMessagePublisher.class), context.getBean(VueTaskMqProperties.class)));
        context.register(VueTaskMqConfig.class, VueTaskSchedulingConfig.class);
        context.refresh();
        producer = context.getBean(DefaultMQProducer.class);
        properties = context.getBean(VueTaskMqProperties.class);
        publisher = context.getBean(VueTaskMessagePublisher.class);
        dispatcher = context.getBean(VueTaskDispatchScheduler.class);
        generationListener = context.getBean(VueGenerationTaskConsumer.class);
        buildListener = context.getBean(VueBuildTaskConsumer.class);
        producer.fetchPublishMessageQueues(properties.getGenerationTopic());
        producer.fetchPublishMessageQueues(properties.getBuildTopic());
        UserService users = mock(UserService.class);
        when(users.getLoginUser(any())).thenReturn(User.builder().id(7L).build());
        mvc = MockMvcBuilders.standaloneSetup(new VueTaskController(users, tasks, publisher, events),
                        new VueTaskPreviewController(users, buildWorkspace))
                .setControllerAdvice(new GlobalExceptionHandler())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(json), new ResourceHttpMessageConverter()).build();
    }

    /** 每例只清空临时库业务数据，独立主题上的旧消息由任务领取条件直接跳过。 */
    @BeforeEach
    void resetFixture() {
        jdbc.update("DELETE FROM chat_history");
        jdbc.update("DELETE FROM vue_generation_task");
        jdbc.update("DELETE FROM app");
        jdbc.update("INSERT INTO app (id,userId,codeGenType) VALUES (42,7,'vue_project'),(43,7,'vue_project'),(44,7,'vue_project')");
        generationCalls.set(0);
        buildCalls.set(0);
        failNextBuild.set(false);
        generationGate.set(null);
        reset(publisher, buildListener);
        clearInvocations(generationListener);
    }

    /** 真实 MQ 消费先产生可补读的片段，再实时输出并完成构建，重复消息不重复执行。 */
    @Test
    void httpToRealMqGenerationBuildAndPreviewIsIdempotent() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        generationGate.set(gate);
        long id;
        org.springframework.test.web.servlet.MvcResult output;
        try {
            id = submit("end-to-end");
            await(() -> generationCalls.get() == 1, "生成消费者未收到任务");
            assertEquals(VueGenerationTaskStatus.GENERATING, mapper.selectOneById(id).getStatus());
            assertEquals(0, buildCalls.get());
            assertEquals(id, submit("end-to-end"));
            output = mvc.perform(get("/vue-tasks/" + id + "/events").accept(MediaType.TEXT_EVENT_STREAM))
                    .andExpect(request().asyncStarted()).andReturn();
            // A short model response may share a batch. Wait for its first batch before opening the gate.
            var liveResponse = output.getResponse();
            await(() -> new String(liveResponse.getContentAsByteArray(), java.nio.charset.StandardCharsets.UTF_8)
                    .contains("id:1"), "第一个输出批次未送达");
        } finally {
            gate.countDown();
        }
        mvc.perform(asyncDispatch(output)).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("event:snapshot")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("id:1")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("event:chunk")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("id:2")))
                .andExpect(content().string(org.hamcrest.Matchers.containsString("event:done")));
        VueGenerationTask ready = awaitState(id, VueGenerationTaskStatus.READY);
        assertEquals(2L, ready.getAttemptNo());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM chat_history", Integer.class));
        mvc.perform(get("/vue-tasks/" + id)).andExpect(jsonPath("$.data.status").value("READY"));
        mvc.perform(get("/vue-tasks/latest").param("appId", "42"))
                .andExpect(jsonPath("$.data.latestReadyTaskId").value(Long.toString(id)));
        mvc.perform(get("/vue-tasks/" + id + "/preview/")).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("MQ-ready")));
        mvc.perform(get("/vue-tasks/" + id + "/preview/assets/main.js")).andExpect(status().isOk());
        mvc.perform(get("/vue-tasks/" + id + "/preview/assets/main.css")).andExpect(status().isOk());
        clearInvocations(generationListener, buildListener);
        byte[] body = json.writeValueAsBytes(Map.of("taskId", Long.toString(id)));
        for (int i = 0; i < 3; i++) {
            producer.send(new Message(properties.getGenerationTopic(), body));
            producer.send(new Message(properties.getBuildTopic(), body));
        }
        await(() -> mockingDetails(generationListener).getInvocations().size() >= 3
                && mockingDetails(buildListener).getInvocations().size() >= 3, "重复消息没有到达两个消费者");
        assertEquals(1, generationCalls.get());
        assertEquals(1, buildCalls.get());
        assertEquals(2L, mapper.selectOneById(id).getAttemptNo());
    }

    /** 生成已提交但构建通知丢失时，数据库补发真正经 MQ 唤醒构建，AI 只执行一次。 */
    @Test
    void queuedBuildRepairsMissingHandoffWithoutRepeatingAi() throws Exception {
        AtomicBoolean loseBuildNotice = new AtomicBoolean(true);
        doAnswer(invocation -> {
            long id = invocation.getArgument(0);
            if (mapper.selectOneById(id).getStatus() == VueGenerationTaskStatus.BUILD_QUEUED
                    && loseBuildNotice.get()) {
                throw new IllegalStateException("测试生成提交后的构建通知失败");
            }
            return invocation.callRealMethod();
        }).when(publisher).publishQueuedTask(anyLong());
        long id = submit("handoff-loss");
        awaitState(id, VueGenerationTaskStatus.BUILD_QUEUED);
        assertEquals(0, buildCalls.get());
        loseBuildNotice.set(false);
        dispatcher.dispatchQueuedTasks();
        awaitState(id, VueGenerationTaskStatus.READY);
        assertEquals(1, generationCalls.get());
        assertEquals(1, buildCalls.get());
    }

    /** 不触发手工补发，让 Broker 重投第一次交接失败的生成消息。 */
    @Test
    void brokerRedeliversUnacknowledgedGenerationWithoutCallingTheModelAgain() throws Exception {
        var firstHandoff = new java.util.concurrent.atomic.AtomicLong();
        doAnswer(call -> {
            long taskId = call.getArgument(0);
            if (mapper.selectOneById(taskId).getStatus() == VueGenerationTaskStatus.BUILD_QUEUED
                    && firstHandoff.compareAndSet(0, System.nanoTime())) {
                throw new IllegalStateException("第一次交接失败，请求 Broker 重投");
            }
            return call.callRealMethod();
        }).when(publisher).publishQueuedTask(anyLong());
        double firstRetries = deliveries("first", "retry");
        double redeliveries = deliveries("redelivery", "ack");
        long id = submit("broker-redelivery");
        awaitState(id, VueGenerationTaskStatus.READY);
        await(() -> deliveries("first", "retry") > firstRetries && deliveries("redelivery", "ack") > redeliveries,
                "未观察到监听器的重试与重投确认");
        ArgumentCaptor<List<MessageExt>> batches = ArgumentCaptor.captor();
        verify(generationListener, atLeast(2)).consumeMessage(batches.capture(), any());
        assertTrue(batches.getAllValues().stream().flatMap(List::stream).anyMatch(message ->
                message.getReconsumeTimes() > 0 && ("QUEUED:" + id).equals(message.getKeys())
                        && properties.getGenerationTopic().equals(message.getProperty(
                        MessageConst.PROPERTY_RETRY_TOPIC))));
        assertEquals(1, generationCalls.get());
        assertEquals(1, buildCalls.get());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM chat_history", Integer.class));
        System.out.printf("MQ_DRILL redelivery_to_ready_ms=%d generation_calls=%d build_calls=%d%n",
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - firstHandoff.get()), generationCalls.get(), buildCalls.get());
    }

    private double deliveries(String delivery, String outcome) {
        return meters.counter("webforge.vue.mq.deliveries", "stage", "generation", "delivery", delivery,
                "outcome", outcome).count();
    }

    /** 只停止本次隔离 Broker，投递失败仍返回任务 ID，恢复后用补发任务完成真实链路。 */
    @Test
    void brokerOutageKeepsAcceptedTaskAndRedispatchesAfterRecovery() throws Exception {
        long id;
        long restartStarted;
        brokerCommand("stop");
        try {
            id = submit("broker-outage");
            assertEquals(VueGenerationTaskStatus.QUEUED, mapper.selectOneById(id).getStatus());
            assertEquals(0, generationCalls.get());
        } finally {
            restartStarted = System.nanoTime();
            brokerCommand("start");
        }
        await(() -> {
            dispatcher.dispatchQueuedTasks();
            return mapper.selectOneById(id).getStatus() == VueGenerationTaskStatus.READY;
        }, "Broker 恢复后任务未由补发完成");
        assertEquals(1, generationCalls.get());
        assertEquals(1, buildCalls.get());
        System.out.printf("MQ_DRILL restart_to_ready_ms=%d generation_calls=%d build_calls=%d%n",
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - restartStarted), generationCalls.get(), buildCalls.get());
    }

    /** 构建失败由接口重新入队，原源码复用，尝试号递增，生成消费者不会再次调用 AI。 */
    @Test
    void retryBuildThroughHttpAndMqReusesFrozenSource() throws Exception {
        failNextBuild.set(true);
        long id = submit("retry-build");
        VueGenerationTask failed = awaitState(id, VueGenerationTaskStatus.BUILD_FAILED);
        String before = sources.calculateSourceHash(artifactRoot.resolve(failed.getSourceRef()));
        mvc.perform(post("/vue-tasks/" + id + "/retry-build"))
                .andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data").value(true));
        VueGenerationTask ready = awaitState(id, VueGenerationTaskStatus.READY);
        assertEquals(3L, ready.getAttemptNo());
        assertEquals(failed.getSourceRef(), ready.getSourceRef());
        assertEquals(before, sources.calculateSourceHash(artifactRoot.resolve(ready.getSourceRef())));
        assertEquals(1, generationCalls.get());
        assertEquals(2, buildCalls.get());
    }

    @Test
    void killedBuilderAfterPublicationRecoversThroughBrokerAndServesOnlyNewAttempt() throws Exception {
        var first = new AtomicBoolean(true);
        var delivered = new CountDownLatch(1);
        var workerLost = new CountDownLatch(1);
        var redelivered = new CountDownLatch(1);
        String requestId = "worker-died-before-ready";
        doAnswer(call -> {
            List<MessageExt> batch = call.getArgument(0);
            var message = batch.getFirst();
            long id = json.readTree(message.getBody()).get("taskId").asLong();
            var row = mapper.selectOneById(id);
            if (row == null || !requestId.equals(row.getRequestId())) return call.callRealMethod();
            System.out.printf("BUILD_RECOVERY_DELIVERY task=%d reconsume=%d status=%s%n",
                    id, message.getReconsumeTimes(), row.getStatus());
            if (first.compareAndSet(true, false)) {
                // The first real notification delegates the build to the child JVM.
                delivered.countDown();
                assertTrue(workerLost.await(90, TimeUnit.SECONDS), "parent did not release the delivery");
                call.getArgument(1, org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyContext.class)
                        .setDelayLevelWhenNextConsume(1);
                return org.apache.rocketmq.client.consumer.listener.ConsumeConcurrentlyStatus.RECONSUME_LATER;
            }
            Object result = call.callRealMethod();
            if (message.getReconsumeTimes() > 0 && row.getStatus() == VueGenerationTaskStatus.BUILDING) {
                redelivered.countDown();
            }
            return result;
        }).when(buildListener).consumeMessage(anyList(), any());

        long id = submit(requestId);
        Path work = Files.createTempDirectory(storage, "doomed-builder-");
        Path signal = work.resolve("before-ready");
        Path output = work.resolve("worker.log");
        String orphan;
        String sourceRef;
        try {
            assertTrue(delivered.await(40, TimeUnit.SECONDS), "first build notification not received");
            var process = startCrashWorker(id, work, output);
            try {
                long timeout = System.nanoTime() + TimeUnit.SECONDS.toNanos(55);
                while (process.isAlive() && !Files.isRegularFile(signal) && System.nanoTime() < timeout) Thread.sleep(100);
                assertTrue(Files.isRegularFile(signal),
                        new String(Files.readAllBytes(output), java.nio.charset.StandardCharsets.UTF_8));
                orphan = Files.readString(signal);
                assertEquals("build-2", Files.readString(artifactRoot.resolve(orphan).resolve("attempt.txt")));
                var inFlight = mapper.selectOneById(id);
                assertEquals(VueGenerationTaskStatus.BUILDING, inFlight.getStatus());
                assertNull(inFlight.getDistRef());
                sourceRef = inFlight.getSourceRef();
                mvc.perform(get("/vue-tasks/" + id + "/preview/attempt.txt")).andExpect(status().isNotFound());
            } finally {
                process.destroyForcibly();
                assertTrue(process.waitFor(15, TimeUnit.SECONDS), "worker did not exit");
            }
        } finally {
            workerLost.countDown();
        }
        assertTrue(redelivered.await(40, TimeUnit.SECONDS), "expected a redelivery before running the timeout sweep");
        assertEquals(0, buildCalls.get());
        await(() -> tasks.expireTasks(10) == 1, "expired BUILDING was not requeued");
        var queued = mapper.selectOneById(id);
        assertEquals(VueGenerationTaskStatus.BUILD_QUEUED, queued.getStatus());
        assertEquals(2L, queued.getAttemptNo());
        assertEquals(1, queued.getBuildRecoveryCount());
        assertEquals(sourceRef, queued.getSourceRef());
        assertFalse(tasks.completeBuild(id, 2, orphan));
        assertFalse(tasks.failBuild(id, 2, "LATE", "late worker"));
        dispatcher.dispatchQueuedTasks();
        var ready = awaitState(id, VueGenerationTaskStatus.READY);
        assertEquals(3L, ready.getAttemptNo());
        assertEquals(sourceRef, ready.getSourceRef());
        assertNotEquals(orphan, ready.getDistRef());
        assertFalse(tasks.completeBuild(id, 2, orphan));
        mvc.perform(get("/vue-tasks/" + id + "/preview/attempt.txt"))
                .andExpect(status().isOk()).andExpect(content().string("build-3"));
        assertEquals(1, generationCalls.get());
        assertEquals(1, buildCalls.get());
        System.out.printf("BUILD_RECOVERY expired_attempt=2 ready_attempt=%d recoveries=%d generation_calls=%d%n",
                ready.getAttemptNo(), ready.getBuildRecoveryCount(), generationCalls.get());
    }

    private Process startCrashWorker(long id, Path work, Path output) throws Exception {
        Path args = work.resolve("java.args");
        Files.writeString(args, "-cp\n\"" + System.getProperty("java.class.path").replace('\\', '/') + "\"\n"
                + VueCrashBuildWorker.class.getName());
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + args, Long.toString(id), work.toString(), artifactRoot.toString())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
    }

    /** 实际补发 SQL 按阶段、有效期、ID 游标和批量上限筛选，过期任务留给超时收尾。 */
    @Test
    void realQueueQueryFiltersExpiryAndRespectsCursorAndLimit() {
        long first = tasks.submit(new VueGenerationTaskSubmitRequest(42, 7, "query-1", "作品集", null));
        long second = tasks.submit(new VueGenerationTaskSubmitRequest(43, 7, "query-2", "作品集", null));
        long expired = tasks.submit(new VueGenerationTaskSubmitRequest(44, 7, "query-3", "作品集", null));
        jdbc.update("UPDATE vue_generation_task SET deadline_at=UTC_TIMESTAMP(3)-INTERVAL 1 SECOND WHERE id=?", expired);
        assertEquals(List.of(first), mapper.selectQueuedTaskIds(VueGenerationTaskStatus.QUEUED, 0, 1));
        assertEquals(List.of(second), mapper.selectQueuedTaskIds(VueGenerationTaskStatus.QUEUED, first, 5));
        assertTrue(mapper.selectQueuedTaskIds(VueGenerationTaskStatus.BUILD_QUEUED, 0, 5).isEmpty());
        assertTrue(mapper.selectQueuedTaskIds(VueGenerationTaskStatus.GENERATING, 0, 5).isEmpty());
    }

    /** 关闭 Spring 后原生生产者、消费者和定时线程应全部退出。 */
    @AfterAll
    void closeClients() throws Exception {
        CountDownLatch gate = generationGate.get();
        if (gate != null) {
            gate.countDown();
        }
        try {
            if (context != null) context.close();
        } finally {
            if (nativeBroker != null) nativeBroker.close();
        }
    }

    /** 通过真实 MVC 入参、序列化和受理事务取得字符串任务 ID。 */
    private long submit(String requestId) throws Exception {
        String response = mvc.perform(post("/vue-tasks").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("appId", "42", "requestId", requestId, "prompt", "作品集"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
                .andReturn().getResponse().getContentAsString();
        assertTrue(json.readTree(response).get("data").isTextual());
        return Long.parseLong(json.readTree(response).get("data").asText());
    }

    /** 用有界轮询等待异步链路，并在失败时给出实际数据库状态。 */
    private VueGenerationTask awaitState(long id, VueGenerationTaskStatus expected) throws Exception {
        await(() -> mapper.selectOneById(id).getStatus() == expected,
                "未到达 " + expected + "，taskId=" + id);
        return mapper.selectOneById(id);
    }

    /** 测试最多等待四十秒，不使用无界等待或阻塞业务线程。 */
    private void await(BooleanSupplier condition, String message) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(40).toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(100);
        }
        fail(message + "; tasks=" + jdbc.queryForList("SELECT id,status,error_summary FROM vue_generation_task"));
    }

    /** 重启本次创建的子进程或明确命名的 Compose 测试服务。 */
    private void brokerCommand(String command) throws Exception {
        assertTrue(List.of("start", "stop").contains(command));
        if (nativeBroker != null) {
            if (command.equals("start")) nativeBroker.startBroker();
            else nativeBroker.stopBroker();
            return;
        }
        assertEquals("web-forge-vue-mq-test", System.getenv("VUE_MQ_TEST_PROJECT"));
        Path compose = Path.of(System.getenv("VUE_MQ_TEST_COMPOSE_FILE")).toAbsolutePath().normalize();
        assertTrue(compose.endsWith(Path.of("docker/rocketmq/compose.yml")) && Files.isRegularFile(compose));
        Path log = storage.resolve("broker-" + command + ".log");
        Process process = new ProcessBuilder("docker", "compose", "-p", "web-forge-vue-mq-test", "-f",
                compose.toString(), command, "broker").redirectErrorStream(true).redirectOutput(log.toFile()).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Docker 操作超时");
        assertEquals(0, process.exitValue(), Files.readString(log));
    }
}
