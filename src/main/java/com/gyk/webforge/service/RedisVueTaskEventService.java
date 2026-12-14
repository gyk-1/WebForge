package com.gyk.webforge.service;

import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

/** Shared, bounded output history. All keys of a task share the same Redis Cluster hash slot. */
@Service
@Slf4j
@ConditionalOnProperty(prefix = "web-forge.vue-task", name = "event-store", havingValue = "redis", matchIfMissing = true)
public class RedisVueTaskEventService implements VueTaskEventService {
    private static final int MAX_BYTES = 128 * 1024;
    private static final String TTL_SECONDS = "1800";
    private static final String LEASE_MS = "30000";
    private static final Duration POLL_INTERVAL = Duration.ofMillis(250);
    private static final Event IDLE = new Event("idle", 0, "", false);
    private static final Event DONE = new Event("done", 0, "", false);
    private static final DefaultRedisScript<Long> APPEND = script("append", Long.class);
    private static final DefaultRedisScript<List> READ = script("read", List.class);
    private static final DefaultRedisScript<Long> LEASE = script("lease", Long.class);
    private static final DefaultRedisScript<Long> FINISH = new DefaultRedisScript<>(
            "redis.call('HSET', KEYS[1], 'done', '1'); return redis.call('EXPIRE', KEYS[1], ARGV[1])", Long.class);

    private final StringRedisTemplate redis;

    public RedisVueTaskEventService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    private static <T> DefaultRedisScript<T> script(String name, Class<T> type) {
        var script = new DefaultRedisScript<T>();
        script.setLocation(new ClassPathResource("redis/vue-output-" + name + ".lua"));
        script.setResultType(type);
        return script;
    }

    private static String key(long taskId) {
        return "webforge:vue:output:{" + taskId + "}";
    }

    @Override
    public void append(long taskId, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        boolean shortened = bytes.length > MAX_BYTES;
        if (shortened) {
            int start = bytes.length - MAX_BYTES;
            while ((bytes[start] & 0xc0) == 0x80) {
                start++;
            }
            text = new String(bytes, start, bytes.length - start, StandardCharsets.UTF_8);
        }
        redis.execute(APPEND, List.of(key(taskId)), text, shortened ? "1" : "0", "2048",
                Integer.toString(MAX_BYTES), TTL_SECONDS);
    }

    @Override
    public void finish(long taskId) {
        redis.execute(FINISH, List.of(key(taskId)), TTL_SECONDS);
    }

    @Override
    public Flux<Event> subscribe(long taskId, long lastSequence) {
        String outputKey = key(taskId);
        return Flux.usingWhen(
                Mono.fromCallable(() -> acquire(outputKey)).subscribeOn(Schedulers.boundedElastic()),
                lease -> readUntilDone(outputKey, lease, lastSequence),
                this::release);
    }

    private record Lease(String key, String token) {
    }

    private Lease acquire(String outputKey) {
        String token = UUID.randomUUID().toString();
        List<String> slots = IntStream.range(0, 8).mapToObj(i -> outputKey + ":reader:" + i).toList();
        Long index = redis.execute(LEASE, slots, "acquire", token, LEASE_MS);
        if (index == null || index == 0) {
            throw new BusinessException(ErrorCode.TOO_MANY_REQUEST, "此任务的实时连接过多");
        }
        return new Lease(slots.get(index.intValue() - 1), token);
    }

    private Mono<Void> release(Lease lease) {
        return Mono.<Void>fromRunnable(() -> redis.execute(LEASE, List.of(lease.key()), "release", lease.token()))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(error -> {
                    log.warn("释放 SSE 连接名额失败，将等待 Redis 租约到期", error);
                    return Mono.empty();
                });
    }

    private Flux<Event> readUntilDone(String outputKey, Lease lease, long lastSequence) {
        // One read at a time per connection. Following reads start at the exact cursor returned by Redis.
        class Reader {
            long cursor = lastSequence;
            boolean initial = true;

            Event read() {
                List<?> result = redis.execute(READ, List.of(outputKey, lease.key()), lease.token(),
                        Long.toString(cursor), initial ? "1" : "0", LEASE_MS);
                initial = false;
                return switch ((String) result.getFirst()) {
                    case "lost" -> throw new IllegalStateException("实时连接租约已过期");
                    case "idle" -> IDLE;
                    case "done" -> DONE;
                    case "snapshot", "chunk" -> {
                        cursor = Long.parseLong((String) result.get(1));
                        yield new Event((String) result.getFirst(), cursor, (String) result.get(2),
                                "1".equals(result.get(3)));
                    }
                    default -> throw new IllegalStateException("未知的实时输出事件");
                };
            }
        }
        var reader = new Reader();
        return Mono.fromCallable(reader::read).subscribeOn(Schedulers.boundedElastic())
                .repeatWhen(completed -> completed.delayElements(POLL_INTERVAL))
                .takeUntil(event -> event == DONE)
                .filter(event -> event != IDLE)
                .take(Duration.ofMinutes(10));
    }
}
