package com.gyk.webforge.service.support;

import com.gyk.webforge.exception.BusinessException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class AppOperationGuardTest {
    private final AppOperationGuard guard = new AppOperationGuard();

    @Test
    void simultaneousRequestsForOneAppHaveExactlyOneWinner() throws Exception {
        CountDownLatch ready = new CountDownLatch(12);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(12)) {
            var futures = new ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 12; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        assertTrue(start.await(5, TimeUnit.SECONDS));
                        guard.start(1L);
                        accepted.incrementAndGet();
                    } catch (BusinessException expected) {
                        // 竞争失败是预期的业务拒绝。
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            for (var future : futures) future.get(5, TimeUnit.SECONDS);
        }
        assertEquals(1, accepted.get());
        assertTrue(guard.isBusy(1L));
        assertNotNull(guard.start(2L));
    }

    @Test
    void staleGenerationCannotReleaseNewOperation() {
        UUID old = guard.start(1L);
        guard.finishGeneration(1L, old);
        UUID current = guard.start(1L);
        guard.finishGeneration(1L, old);
        assertTrue(guard.ownsGeneration(1L, current));
    }

    @Test
    void handoffStaysBusyUntilMatchingTaskFinishes() {
        UUID token = guard.start(1L);
        guard.attachTask(1L, token, 100L);
        guard.finishGeneration(1L, token);
        guard.finishTask(1L, 99L);
        guard.finishTask(1L, null);
        assertTrue(guard.ownsTask(1L, 100L));
        assertFalse(guard.ownsTask(1L, null));
        assertThrows(BusinessException.class, () -> guard.start(1L));
        guard.finishTask(1L, 100L);
        UUID next = guard.start(1L);
        guard.finishTask(1L, 100L);
        assertTrue(guard.ownsGeneration(1L, next));
    }

    @Test
    void invalidHandoffDoesNotReplaceCurrentOwner() {
        UUID token = guard.start(1L);
        assertThrows(IllegalStateException.class, () -> guard.attachTask(1L, UUID.randomUUID(), 100L));
        assertTrue(guard.ownsGeneration(1L, token));
        guard.attachTask(1L, token, 100L);
        assertThrows(IllegalStateException.class, () -> guard.attachTask(1L, token, 101L));
        assertTrue(guard.ownsTask(1L, 100L));
    }
}
