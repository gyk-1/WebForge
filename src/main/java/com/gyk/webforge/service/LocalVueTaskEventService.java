package com.gyk.webforge.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.gyk.webforge.exception.BusinessException;
import com.gyk.webforge.exception.ErrorCode;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;
import reactor.util.concurrent.Queues;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/** 在单个后端实例中保留生成输出，并按任务隔离每条 SSE 连接。 */
@Service
@ConditionalOnProperty(prefix = "web-forge.vue-task", name = "event-store", havingValue = "memory")
public class LocalVueTaskEventService implements VueTaskEventService {
    private static final int MAX_CHUNKS = 2048;
    private static final int MAX_TEXT_LENGTH = 128 * 1024;
    private static final int MAX_SUBSCRIBERS = 8;
    private static final Event DONE = new Event("done", 0, "", false);
    private final Cache<Long, TaskOutput> outputs = Caffeine.newBuilder()
            .maximumSize(512).expireAfterAccess(Duration.ofMinutes(30)).build();

    /** 保存一个输出片段，并按顺序放进当前订阅者各自的发送队列。 */
    public void append(long taskId, String text) {
        TaskOutput output = outputs.get(taskId, ignored -> new TaskOutput());
        synchronized (output) {
            if (output.finished) {
                return;
            }
            // 极大单个片段在发送前截断，避免一个片段占满全部连接的缓冲区。
            boolean shortened = text.length() > MAX_TEXT_LENGTH;
            if (shortened) {
                int start = text.length() - MAX_TEXT_LENGTH;
                if (Character.isLowSurrogate(text.charAt(start))) {
                    start++;
                }
                text = text.substring(start);
                output.truncated = true;
                output.history.clear();
                output.textLength = 0;
            }
            Event event = new Event(shortened ? "snapshot" : "chunk", ++output.sequence, text, shortened);
            output.history.addLast(event);
            output.textLength += text.length();
            while (output.history.size() > MAX_CHUNKS || output.textLength > MAX_TEXT_LENGTH) {
                output.textLength -= output.history.removeFirst().text().length();
                output.truncated = true;
            }
            output.subscribers.removeIf(subscriber -> {
                if (subscriber.tryEmitNext(event).isSuccess()) {
                    return false;
                }
                // 慢连接退出后可以重连补读，发布线程无需等待网络。
                subscriber.tryEmitComplete();
                return true;
            });
        }
    }

    /** 首次连接发送快照，重连时按最后收到的序号补发；补发入队和登记订阅使用同一把锁。 */
    public Flux<Event> subscribe(long taskId, long lastSequence) {
        return Flux.defer(() -> {
            TaskOutput output = outputs.get(taskId, ignored -> new TaskOutput());
            var subscriber = Sinks.many().unicast().onBackpressureBuffer(Queues.<Event>get(256).get());
            synchronized (output) {
                if (output.finished) {
                    return Flux.just(DONE);
                }
                if (output.subscribers.size() >= MAX_SUBSCRIBERS) {
                    return Flux.error(new BusinessException(ErrorCode.TOO_MANY_REQUEST, "此任务的实时连接过多"));
                }
                long firstSequence = output.history.isEmpty() ? 1 : output.history.getFirst().sequence();
                boolean canResume = lastSequence > 0 && lastSequence >= firstSequence - 1
                        && lastSequence <= output.sequence
                        && (lastSequence >= firstSequence || !"snapshot".equals(output.history.getFirst().type()));
                StringBuilder text = new StringBuilder();
                for (Event event : output.history) {
                    if (!canResume || event.sequence() > lastSequence) {
                        text.append(event.text());
                    }
                }
                subscriber.tryEmitNext(new Event(canResume ? "chunk" : "snapshot", output.sequence,
                        text.toString(), !canResume && output.truncated));
                output.subscribers.add(subscriber);
            }
            return subscriber.asFlux()
                    .publishOn(Schedulers.boundedElastic(), 1)
                    .take(Duration.ofMinutes(10))
                    .doFinally(signal -> {
                        synchronized (output) {
                            output.subscribers.remove(subscriber);
                        }
                    });
        });
    }

    /** 聊天历史提交后结束实时输出，晚到的连接直接收到完成通知。 */
    public void finish(long taskId) {
        TaskOutput output = outputs.get(taskId, ignored -> new TaskOutput());
        synchronized (output) {
            output.finished = true;
            output.history.clear();
            output.textLength = 0;
            for (var subscriber : output.subscribers) {
                subscriber.tryEmitNext(DONE);
                subscriber.tryEmitComplete();
            }
            output.subscribers.clear();
        }
    }

    /** 每个任务的输出缓存和订阅登记共用这一把锁。 */
    private static final class TaskOutput {
        private final ArrayDeque<Event> history = new ArrayDeque<>();
        private final List<Sinks.Many<Event>> subscribers = new ArrayList<>();
        private long sequence;
        private int textLength;
        private boolean truncated;
        private boolean finished;
    }
}
