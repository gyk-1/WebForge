package com.gyk.webforge.service;

import com.gyk.webforge.controller.VueTaskController;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.model.entity.User;
import com.gyk.webforge.model.enums.VueGenerationTaskStatus;
import com.gyk.webforge.model.vo.vuetask.VueTaskProgressVO;
import com.gyk.webforge.mq.VueTaskMessagePublisher;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.jedis.JedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import reactor.core.Disposable;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@EnabledIfEnvironmentVariable(named = "VUE_TASK_TEST_REDIS_SERVER", matches = ".+")
@org.junit.jupiter.api.Tag("external-service")
class VueTaskRedisEventsIntegrationTest {
    @TempDir static Path temp;
    private static final Duration WAIT = Duration.ofSeconds(8);
    private static final String secret = UUID.randomUUID().toString();
    private static Process server;
    private static int port;
    private static JedisConnectionFactory connectionA, connectionB;
    private static StringRedisTemplate redis;
    private static RedisVueTaskEventService nodeA, nodeB;

    @BeforeAll
    static void startRedis() throws Exception {
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        Path config = temp.resolve("fixture.conf");
        Files.writeString(config, "bind 127.0.0.1\nport " + port + "\nsave \"\"\nappendonly no\ndbfilename "
                + temp.getFileName() + ".rdb\nrequirepass " + secret + "\n");
        // The Windows console host can retain its working directory briefly after Redis exits.
        // Only the config and producer logs need to live under the JUnit-managed directory.
        server = new ProcessBuilder(System.getenv("VUE_TASK_TEST_REDIS_SERVER"), config.toString())
                .directory(temp.getParent().toFile()).redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        connectionA = connect(port, secret);
        connectionB = connect(port, secret);
        redis = new StringRedisTemplate(connectionA);
        await(() -> {
            if (!server.isAlive()) throw new AssertionError("Redis fixture exited");
            try { return Boolean.FALSE.equals(redis.hasKey("fixture-ready")); }
            catch (org.springframework.dao.DataAccessException notReady) { return false; }
        });
        nodeA = new RedisVueTaskEventService(redis);
        nodeB = new RedisVueTaskEventService(new StringRedisTemplate(connectionB));
    }

    private static JedisConnectionFactory connect(int port, String password) {
        var config = new RedisStandaloneConfiguration("127.0.0.1", port);
        config.setPassword(password);
        var factory = new JedisConnectionFactory(config);
        factory.afterPropertiesSet();
        return factory;
    }

    @Test
    void bootWiresSharedRedisByDefaultAndMemoryOnlyWhenSelected() {
        var context = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RedisAutoConfiguration.class))
                .withPropertyValues("spring.data.redis.host=127.0.0.1", "spring.data.redis.port=" + port,
                        "spring.data.redis.password=" + secret)
                .withUserConfiguration(RedisVueTaskEventService.class, LocalVueTaskEventService.class);
        context.run(app -> {
            var store = app.getBean(VueTaskEventService.class);
            assertInstanceOf(RedisVueTaskEventService.class, store);
            store.append(106, "Boot");
            assertEquals("Boot", nodeB.subscribe(106, 0).blockFirst(WAIT).text());
        });
        context.withPropertyValues("web-forge.vue-task.event-store=memory").run(app ->
                assertInstanceOf(LocalVueTaskEventService.class, app.getBean(VueTaskEventService.class)));
    }

    @AfterAll
    static void stopRedis() throws Exception {
        if (connectionA != null) connectionA.destroy();
        if (connectionB != null) connectionB.destroy();
        if (server != null) {
            server.destroy();
            if (!server.waitFor(5, TimeUnit.SECONDS)) server.destroyForcibly().waitFor();
        }
    }

    // Entry point for the producer JVM, with no shared heap or Spring context with the reader.
    public static void main(String[] args) {
        var factory = connect(Integer.parseInt(args[0]), System.getenv("VUE_TASK_FIXTURE_SECRET"));
        try {
            new RedisVueTaskEventService(new StringRedisTemplate(factory)).append(101, "另一个进程");
        } finally {
            factory.destroy();
        }
    }

    @Test
    void reconnectReadsOnlyUnseenTextAfterProducerJvmExits() throws Exception {
        nodeA.append(101, "开始");
        var first = nodeA.subscribe(101, 0).blockFirst(WAIT);
        assertEquals(new VueTaskEventService.Event("snapshot", 1, "开始", false), first);

        Path args = temp.resolve("producer.args");
        String classpath = System.getProperty("java.class.path").replace('\\', '/');
        Files.writeString(args, "-cp\n\"" + classpath + "\"\n" + getClass().getName() + "\n" + port);
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + args).redirectErrorStream(true).redirectOutput(temp.resolve("producer.log").toFile());
        process.environment().put("VUE_TASK_FIXTURE_SECRET", secret);
        Process child = process.start();
        try {
            assertTrue(child.waitFor(30, TimeUnit.SECONDS), "producer JVM timed out");
            assertEquals(0, child.exitValue(), () -> readLog(temp.resolve("producer.log")));
        } finally {
            if (child.isAlive()) child.destroyForcibly().waitFor();
        }
        assertEquals(new VueTaskEventService.Event("chunk", 2, "另一个进程", false),
                nodeB.subscribe(101, first.sequence()).blockFirst(WAIT));
        assertEquals("开始另一个进程", nodeB.subscribe(101, 0).blockFirst(WAIT).text());
        var users = mock(UserService.class);
        var tasks = mock(VueGenerationTaskService.class);
        when(users.getLoginUser(any())).thenReturn(User.builder().id(7L).build());
        when(tasks.getTask(101, 7)).thenReturn(new VueTaskProgressVO(101L, 42L, null,
                VueGenerationTaskStatus.GENERATING, 1L, null, null, null, null, null, null));
        var mvc = MockMvcBuilders.standaloneSetup(new VueTaskController(users, tasks,
                mock(VueTaskMessagePublisher.class), nodeB)).build();
        var reconnect = mvc.perform(get("/vue-tasks/101/events").accept(MediaType.TEXT_EVENT_STREAM)
                        .header("Last-Event-ID", first.sequence()))
                .andExpect(request().asyncStarted()).andReturn();
        await(() -> new String(reconnect.getResponse().getContentAsByteArray(), StandardCharsets.UTF_8).contains("id:2"));
        nodeA.finish(101);
        var response = mvc.perform(asyncDispatch(reconnect)).andExpect(status().isOk()).andReturn().getResponse();
        String wire = response.getContentAsString(StandardCharsets.UTF_8);
        assertTrue(wire.contains("event:chunk") && wire.contains("另一个进程"), wire);
        assertTrue(wire.contains("event:done"), wire);
        assertFalse(wire.contains("开始"), wire);
    }

    @Test
    void activeReaderDrainsLastBatchBeforeDoneAndLateWritesAreIgnored() throws Exception {
        long id = 102;
        var started = new CompletableFuture<Void>();
        var received = nodeB.subscribe(id, 0).doOnNext(event -> started.complete(null)).collectList().toFuture();
        started.get(8, TimeUnit.SECONDS);
        nodeA.append(id, "A");
        nodeA.append(id, "B");
        nodeA.finish(id);
        nodeA.append(id, "late");
        var result = received.get(8, TimeUnit.SECONDS);
        assertEquals("snapshot", result.getFirst().type());
        assertEquals("done", result.getLast().type());
        assertEquals("AB", result.stream().map(VueTaskEventService.Event::text).reduce("", String::concat));
        assertEquals(2, result.get(result.size() - 2).sequence());
        assertEquals("done", nodeB.subscribe(id, 0).blockFirst(WAIT).type());
        assertTrue(redis.getExpire("webforge:vue:output:{102}") > 0);
    }

    @Test
    void byteBoundResetsWithAValidUtf8SnapshotAndThenResumes() {
        nodeA.append(103, "discard");
        nodeA.append(103, "早" + "🐧".repeat(40_000) + "尾");
        var cut = nodeB.subscribe(103, 1).blockFirst(WAIT);
        assertEquals("snapshot", cut.type());
        assertTrue(cut.truncated());
        assertEquals("🐧".repeat(32_767) + "尾", cut.text());
        nodeA.append(103, "new");
        assertEquals(new VueTaskEventService.Event("chunk", 3, "new", false),
                nodeB.subscribe(103, cut.sequence()).blockFirst(WAIT));
    }

    @Test
    void countBoundAndAheadOfHeadCursorReturnReplacementSnapshot() {
        for (int i = 0; i < 2050; i++) nodeA.append(104, "a");
        var snapshot = nodeB.subscribe(104, 1).blockFirst(WAIT);
        assertEquals(new VueTaskEventService.Event("snapshot", 2050, "a".repeat(2048), true), snapshot);
        assertEquals(snapshot, nodeA.subscribe(104, Long.MAX_VALUE).blockFirst(WAIT));
        assertEquals("aa", nodeB.subscribe(104, 2048).blockFirst(WAIT).text());
    }

    @Test
    void subscriberCapIsSharedAndOldOwnerCannotReleaseReassignedSlot() throws Exception {
        var readers = new ArrayList<Disposable>();
        String firstSlot = "webforge:vue:output:{105}:reader:0";
        try {
            for (int i = 0; i < 8; i++) readers.add(openReader(i % 2 == 0 ? nodeA : nodeB, 105));
            var rejected = assertThrows(BusinessException.class, () -> nodeA.subscribe(105, 0).blockFirst(WAIT));
            assertEquals(ErrorCode.TOO_MANY_REQUEST.getCode(), rejected.getCode());
            String old = redis.opsForValue().get(firstSlot);
            assertNotNull(old);
            assertTrue(redis.expire(firstSlot, Duration.ofMillis(1)));
            await(() -> !redis.hasKey(firstSlot));
            readers.add(openReader(nodeB, 105));
            String replacement = redis.opsForValue().get(firstSlot);
            assertNotNull(replacement);
            assertNotEquals(old, replacement);
            readers.getFirst().dispose();
            // All eight slots still have owners even after cancellation cleanup of the old reader.
            assertThrows(BusinessException.class, () -> nodeA.subscribe(105, 0).blockFirst(WAIT));
            assertEquals(replacement, redis.opsForValue().get(firstSlot));
        } finally {
            readers.forEach(Disposable::dispose);
        }
        await(() -> !redis.hasKey(firstSlot));
    }

    private static Disposable openReader(RedisVueTaskEventService service, long taskId) throws Exception {
        var first = new CompletableFuture<Void>();
        Disposable subscription = service.subscribe(taskId, 0)
                .subscribe(event -> first.complete(null), first::completeExceptionally);
        first.get(8, TimeUnit.SECONDS);
        return subscription;
    }

    private static String readLog(Path path) {
        try { return Files.readString(path); }
        catch (Exception unreadable) { return unreadable.toString(); }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) fail("fixture condition timed out");
            Thread.sleep(20);
        }
    }
}
