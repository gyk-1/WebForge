package com.gyk.webforge.service;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class VueTaskEventServiceTest {
    private final VueTaskEventService events = new LocalVueTaskEventService();

    /** 新连接先读已有快照，登记后立即发布的片段仍按顺序到达。 */
    @Test
    void snapshotPrecedesLiveOutput() throws Exception {
        events.append(13, "已有");
        events.append(14, "另一个任务");
        var received = events.subscribe(13, 0).collectList().toFuture();
        events.append(13, "实时");
        events.finish(13);

        var result = received.get(3, TimeUnit.SECONDS);
        assertEquals(List.of("snapshot", "chunk", "done"), result.stream().map(VueTaskEventService.Event::type).toList());
        assertEquals(List.of("已有", "实时", ""), result.stream().map(VueTaskEventService.Event::text).toList());
        assertEquals(2L, result.get(1).sequence());
    }

    /** 断开后继续保留输出，重连按最后序号只补发未读片段。 */
    @Test
    void reconnectResumesAfterLastReceivedSequence() throws Exception {
        events.append(13, "已读");
        var first = events.subscribe(13, 0).blockFirst(Duration.ofSeconds(3));
        assertNotNull(first);
        events.append(13, "离线");
        events.append(13, "期间");
        var received = events.subscribe(13, first.sequence()).collectList().toFuture();
        events.append(13, "在线");
        events.finish(13);

        var result = received.get(3, TimeUnit.SECONDS);
        assertEquals(List.of("chunk", "chunk", "done"), result.stream().map(VueTaskEventService.Event::type).toList());
        assertEquals(List.of("离线期间", "在线", ""), result.stream().map(VueTaskEventService.Event::text).toList());
        assertEquals(3L, result.getFirst().sequence());
    }

    /** 保留范围不够补齐时返回替换快照，已完成任务直接提示读取落库历史。 */
    @Test
    void missingHistoryUsesSnapshotAndFinishedTaskOnlySendsDone() {
        events.append(13, "已读");
        events.append(13, "新".repeat(140_000));
        var snapshot = events.subscribe(13, 1).blockFirst(Duration.ofSeconds(3));
        assertNotNull(snapshot);
        assertEquals("snapshot", snapshot.type());
        assertTrue(snapshot.truncated());
        assertEquals(128 * 1024, snapshot.text().length());

        events.finish(13);
        var finished = events.subscribe(13, 0).collectList().block(Duration.ofSeconds(3));
        assertNotNull(finished);
        assertEquals(List.of("done"), finished.stream().map(VueTaskEventService.Event::type).toList());
    }
}
