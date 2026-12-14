package com.gyk.webforge.service;

import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import com.gyk.webforge.mapper.VueGenerationTaskMapper;
import com.gyk.webforge.model.dto.vuetask.VueGenerationTaskSubmitRequest;
import com.gyk.webforge.service.impl.VueGenerationTaskServiceImpl;
import com.gyk.webforge.support.VueTaskTestSchema;
import com.mybatisflex.spring.FlexSqlSessionFactoryBean;
import com.mybatisflex.spring.FlexTransactionManager;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Explicit benchmark against the isolated database provisioned by verify.ps1. */
@EnabledIfEnvironmentVariable(named = "VUE_TASK_TEST_MYSQL_URL",
        matches = "jdbc:mysql://(?:localhost|127\\.0\\.0\\.1):[0-9]+/web_forge_vue_task_test_[a-f0-9]+(?:\\?.*)?")
@org.junit.jupiter.api.Tag("external-service")
class VueAdmissionBenchmark {
    private static final int REQUESTS = 192;
    private static final int[] CONCURRENCY = {1, 8, 24};
    private static final int ROUNDS = 3;
    private static final int FIRST_APP = 510000;
    private static final String PROMPT = "更新页面标题";
    private enum Scenario { FRESH, FULL, MIXED, REPLAY }

    private JdbcTemplate jdbc;
    private VueGenerationTaskMapper mapper;
    private final List<String> summaries = new ArrayList<>(List.of(
            "probe,round,scenario,workers,requests,created,replayed,capacity_rejected,elapsed_ms,requests_per_s,p50_ms,p95_ms,p99_ms,quota_calls,quota_total_ms"));
    private final List<String> samples = new ArrayList<>(List.of("probe,round,scenario,workers,request,outcome,elapsed_ns"));

    @Test
    void measureAdmission() throws Exception {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(System.getenv("VUE_TASK_TEST_MYSQL_URL"));
        config.setUsername(System.getenv("VUE_TASK_TEST_MYSQL_USER"));
        config.setPassword(System.getenv("VUE_TASK_TEST_MYSQL_PASSWORD"));
        config.setMaximumPoolSize(24);
        Path directory = Files.createDirectories(Path.of("target", "vue-admission-benchmark"));
        try (var pool = new HikariDataSource(config)) {
            jdbc = new JdbcTemplate(pool);
            jdbc.execute("CREATE TABLE IF NOT EXISTS app (id BIGINT PRIMARY KEY, userId BIGINT NOT NULL,"
                    + " codeGenType VARCHAR(64) NOT NULL, isDelete TINYINT NOT NULL DEFAULT 0) ENGINE=InnoDB");
            VueTaskTestSchema.initialize(pool);
            String database = jdbc.queryForObject("""
                    SELECT CONCAT('mysql=', VERSION(), ', isolation=', @@transaction_isolation,
                                  ', innodb_flush_log_at_trx_commit=', @@innodb_flush_log_at_trx_commit)
                    """, String.class);
            Files.write(directory.resolve("environment.txt"), List.of(database,
                    "java=" + Runtime.version() + ", os=" + System.getProperty("os.name"),
                    "availableProcessors=" + Runtime.getRuntime().availableProcessors(),
                    "serviceObjects=4, hikariPool=24, measuredRequestsPerRound=" + REQUESTS + ", rounds=" + ROUNDS));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM vue_generation_task", Integer.class),
                    "Run this benchmark in a new disposable database");
            var factory = new FlexSqlSessionFactoryBean();
            factory.setDataSource(pool);
            factory.setMapperLocations(new ClassPathResource("mapper/VueGenerationTaskMapper.xml"));
            mapper = new SqlSessionTemplate(factory.getObject()).getMapper(VueGenerationTaskMapper.class);
            for (int i = 0; i < REQUESTS; i++) {
                jdbc.update("INSERT INTO app (id,userId,codeGenType) VALUES (?,7,'vue_project')", FIRST_APP + i);
            }
            // Grow the pool before starting the stopwatch.
            List<Connection> opened = new ArrayList<>();
            try {
                for (int i = 0; i < 24; i++) opened.add(pool.getConnection());
            } finally {
                for (Connection connection : opened) connection.close();
            }
            for (Scenario scenario : Scenario.values()) {
                run(false, 0, scenario, 8, 48);
                run(true, 0, scenario, 8, 48);
            }
            for (int round = 1; round <= ROUNDS; round++) {
                for (int step = 0; step < CONCURRENCY.length; step++) {
                    int workers = CONCURRENCY[(step + round - 1) % CONCURRENCY.length];
                    for (int n = 0; n < Scenario.values().length; n++) {
                        Scenario scenario = Scenario.values()[(n + round - 1) % Scenario.values().length];
                        boolean firstProbe = (round + n + step) % 2 == 0;
                        run(firstProbe, round, scenario, workers, REQUESTS);
                        run(!firstProbe, round, scenario, workers, REQUESTS);
                    }
                }
                System.out.println("Completed admission benchmark round " + round + "/" + ROUNDS);
            }
        }
        Files.write(directory.resolve("rounds.csv"), summaries);
        Files.write(directory.resolve("samples.csv"), samples);
    }

    private void run(boolean probe, int round, Scenario scenario, int workers, int requests) throws Exception {
        jdbc.update("DELETE FROM vue_generation_task WHERE app_id BETWEEN ? AND ?", FIRST_APP, FIRST_APP + REQUESTS - 1);
        int capacity = scenario == Scenario.FULL ? 32 : requests;
        var meters = new SimpleMeterRegistry();
        try {
            var nodes = new ArrayList<VueGenerationTaskService>();
            for (int i = 0; i < 4; i++) {
                nodes.add(new VueGenerationTaskServiceImpl(mapper, new FlexTransactionManager(), capacity, 300, meters, probe));
            }
            long[] seeded = new long[requests];
            for (int i = 0; i < requests; i++) {
                if (scenario == Scenario.REPLAY || (scenario == Scenario.MIXED && i % 4 == 0)) {
                    seeded[i] = nodes.get(0).submit(request(i));
                }
            }
            var quota = meters.get("webforge.vue.admission.quota.acquire").timer();
            long quotaBefore = quota.count();
            double quotaMsBefore = quota.totalTime(TimeUnit.MILLISECONDS);
            long[] durations = new long[requests];
            long[] returned = new long[requests];
            var ready = new CountDownLatch(workers);
            var start = new CountDownLatch(1);
            long elapsed;
            try (var clients = Executors.newFixedThreadPool(workers)) {
                var futures = new ArrayList<java.util.concurrent.Future<?>>();
                for (int client = 0; client < workers; client++) {
                    final int first = client;
                    futures.add(clients.submit(() -> {
                        ready.countDown();
                        if (!start.await(20, TimeUnit.SECONDS)) throw new IllegalStateException("Client start timed out");
                        for (int i = first; i < requests; i += workers) {
                            var node = nodes.get(i % nodes.size());
                            var input = request(i);
                            long begin = System.nanoTime();
                            try {
                                returned[i] = node.submit(input);
                            } catch (BusinessException error) {
                                if (error.getCode() != ErrorCode.TOO_MANY_REQUEST.getCode()) throw error;
                            } finally {
                                durations[i] = System.nanoTime() - begin;
                            }
                        }
                        return null;
                    }));
                }
                assertTrue(ready.await(20, TimeUnit.SECONDS));
                long begin = System.nanoTime();
                start.countDown();
                for (var future : futures) future.get(90, TimeUnit.SECONDS);
                elapsed = System.nanoTime() - begin;
            }
            long rejected = Arrays.stream(returned).filter(id -> id == 0).count();
            long replayed = Arrays.stream(seeded).filter(id -> id != 0).count();
            long created = requests - replayed - rejected;
            assertEquals(scenario == Scenario.FULL ? requests - capacity : 0, rejected);
            for (int i = 0; i < requests; i++) {
                if (seeded[i] != 0) assertEquals(seeded[i], returned[i]);
            }
            assertEquals(probe ? requests - replayed : requests, quota.count() - quotaBefore);
            assertEquals(capacity, jdbc.queryForObject("SELECT COUNT(*) FROM vue_generation_task", Integer.class));
            assertEquals(capacity, Arrays.stream(returned).filter(id -> id != 0).distinct().count());
            if (round == 0) return;
            for (int i = 0; i < requests; i++) {
                String outcome = returned[i] == 0 ? "capacity" : (seeded[i] == 0 ? "created" : "replayed");
                samples.add(String.join(",", "" + probe, "" + round, scenario.name(), "" + workers, "" + i, outcome, "" + durations[i]));
            }
            Arrays.sort(durations);
            summaries.add(String.format(Locale.ROOT, "%s,%d,%s,%d,%d,%d,%d,%d,%.3f,%.3f,%.3f,%.3f,%.3f,%d,%.3f",
                    probe, round, scenario, workers, requests, created, replayed, rejected, elapsed / 1e6, requests * 1e9 / elapsed,
                    msAt(durations, .50), msAt(durations, .95), msAt(durations, .99), quota.count() - quotaBefore,
                    quota.totalTime(TimeUnit.MILLISECONDS) - quotaMsBefore));
        } finally {
            meters.close();
        }
    }

    private static double msAt(long[] sorted, double p) {
        return sorted[(int) Math.ceil(sorted.length * p) - 1] / 1e6;
    }

    private static VueGenerationTaskSubmitRequest request(int i) {
        return new VueGenerationTaskSubmitRequest(FIRST_APP + i, 7, "bench-" + i, PROMPT, null);
    }
}
