package cn.managame.runtime.executor;

import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_CLOSED;
import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_OVERLOADED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.runtime.GameRuntimeException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class KeyedRouteExecutorTest {
    private static void eventually(BooleanSupplier condition, String message) throws InterruptedException {
        for (int i = 0; i < 250 && !condition.getAsBoolean(); i++) TimeUnit.MILLISECONDS.sleep(20);
        assertTrue(condition.getAsBoolean(), message);
    }

    private static void runAndWait(KeyedRouteExecutor executor, long key) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        executor.execute(key, done::countDown);
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    @Test void concurrentNewKeysOnlyAllocateWaitingQueuesOnContention() throws Exception {
        int producers = 8, keys = 1024;
        KeyedRouteExecutor executor = (KeyedRouteExecutor) RouteExecutors.virtualThreads(1, Duration.ofMinutes(1));
        CountDownLatch done = new CountDownLatch(producers * keys);
        try (ExecutorService pool = Executors.newFixedThreadPool(producers)) {
            List<Future<?>> submissions = new ArrayList<>();
            for (int p = 0; p < producers; p++) {
                int first = p * keys;
                submissions.add(pool.submit(() -> {
                    for (int i = 0; i < keys; i++) executor.execute(first + i, done::countDown);
                }));
            }
            for (Future<?> submission : submissions) submission.get(5, TimeUnit.SECONDS);
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals(producers * keys, executor.routes());
            for (int i = 0; i < producers * keys; i++) assertNull(executor.queue(i).tasks);
        } finally {
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test void aNewKeyOverTheLimitIsRefusedUntilAnIdleQueueGoes() throws Exception {
        KeyedRouteExecutor executor = new KeyedRouteExecutor("test", 16, Duration.ofMillis(500), 2);
        try {
            runAndWait(executor, 1);
            runAndWait(executor, 2);
            assertEquals(2, executor.routes());
            GameRuntimeException refused = assertThrows(GameRuntimeException.class, () -> executor.execute(3, () -> {}));
            assertEquals(ROUTE_EXECUTOR_OVERLOADED, refused.errorCode());
            runAndWait(executor, 1);
            eventually(() -> executor.routes() == 0, "idle queues go");
            runAndWait(executor, 3);
        } finally {
            executor.shutdown();
        }
    }

    @Test void concurrentFirstSubmissionsAdmitOneKeyAndAllItsTasks() throws Exception {
        int keys = 8, callers = 2 * keys;
        try (ExecutorService pool = Executors.newFixedThreadPool(callers)) {
            for (int round = 0; round < 50; round++) {
                KeyedRouteExecutor executor = new KeyedRouteExecutor("test", callers, Duration.ofMinutes(1), 1);
                CyclicBarrier start = new CyclicBarrier(callers);
                List<Future<Boolean>> submissions = new ArrayList<>();
                AtomicInteger ran = new AtomicInteger();
                try {
                    for (int i = 0; i < callers; i++) {
                        int key = i % keys;
                        submissions.add(pool.submit(() -> {
                            start.await(5, TimeUnit.SECONDS);
                            try {
                                executor.execute(key, ran::incrementAndGet);
                                return true;
                            } catch (GameRuntimeException refused) {
                                assertEquals(ROUTE_EXECUTOR_OVERLOADED, refused.errorCode());
                                return false;
                            }
                        }));
                    }
                    int accepted = 0;
                    for (Future<Boolean> submission : submissions) if (submission.get(5, TimeUnit.SECONDS)) accepted++;
                    assertEquals(1, executor.routes());
                    assertEquals(2, accepted, "both callers of the admitted key get in");
                } finally {
                    executor.shutdown();
                    assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
                }
                assertEquals(2, ran.get());
            }
        }
    }

    @Test void handOnCanStartANewRouteEvenWhenAllKeysAreTaken() throws Exception {
        KeyedRouteExecutor executor = new KeyedRouteExecutor("test", 16, Duration.ofMinutes(1), 1);
        CountDownLatch handedOn = new CountDownLatch(1);
        try {
            runAndWait(executor, 1);
            executor.handOn(2, handedOn::countDown);
            assertTrue(handedOn.await(5, TimeUnit.SECONDS));
            runAndWait(executor, 2);
            GameRuntimeException refused = assertThrows(GameRuntimeException.class, () -> executor.execute(3, () -> {}));
            assertEquals(ROUTE_EXECUTOR_OVERLOADED, refused.errorCode());
        } finally {
            executor.shutdown();
        }
    }

    @Test void aDrainedQueueStaysAndIsReusedByItsKey() throws Exception {
        KeyedRouteExecutor executor = new KeyedRouteExecutor("test", 16, Duration.ofSeconds(60), RouteExecutors.DEFAULT_MAX_KEYS);
        try {
            runAndWait(executor, 1);
            KeyedRouteExecutor.KeyQueue first = executor.queue(1);
            eventually(first::isIdle, "the drained queue stays, idle");

            runAndWait(executor, 1);
            eventually(first::isIdle, "the queue is idle again");
            assertSame(first, executor.queue(1), "the key's queue is reused, not created again");
        } finally {
            executor.shutdown();
        }
    }

    @Test void eachIdleStartRunsBeforeItsQueuedFollowers() throws Exception {
        KeyedRouteExecutor executor = new KeyedRouteExecutor("test", 2, Duration.ofMinutes(1), 1);
        List<Integer> order = new ArrayList<>();
        try {
            assertThrows(NullPointerException.class, () -> executor.execute(7, null));
            assertEquals(0, executor.routes());
            for (int first : List.of(1, 4)) {
                CountDownLatch release = new CountDownLatch(1);
                try {
                    executor.execute(7, () -> {
                        await(release);
                        order.add(first);
                    });
                    executor.execute(7, () -> order.add(first + 1));
                    assertNotNull(executor.queue(7).tasks);
                    executor.handOn(7, () -> order.add(first + 2));
                } finally {
                    release.countDown();
                }
                eventually(executor.queue(7)::isIdle, "the burst drained");
            }
            assertEquals(List.of(1, 2, 3, 4, 5, 6), order);
        } finally {
            executor.shutdown();
        }
    }

    @Test void queuesIdlePastTheTimeoutAreDroppedAndKeysGetNewOnes() throws Exception {
        KeyedRouteExecutor executor = new KeyedRouteExecutor("test", 16, Duration.ofMillis(100), RouteExecutors.DEFAULT_MAX_KEYS);
        try {
            for (long key = 0; key < 1000; key++) runAndWait(executor, key);
            eventually(() -> executor.queueCount() == 0, "queues idle past the timeout are dropped");
            runAndWait(executor, 1); // a dropped key simply gets a new queue
        } finally {
            executor.shutdown();
        }
    }

    @Test void aBusyQueueIsNeverDropped() throws Exception {
        KeyedRouteExecutor executor = new KeyedRouteExecutor("test", 16, Duration.ofMillis(20), RouteExecutors.DEFAULT_MAX_KEYS);
        try {
            CountDownLatch release = new CountDownLatch(1), ran = new CountDownLatch(2);
            executor.execute(1, () -> await(release));
            executor.execute(1, ran::countDown);
            TimeUnit.MILLISECONDS.sleep(200);   // many sweeps
            KeyedRouteExecutor.KeyQueue busy = executor.queue(1);
            executor.execute(1, ran::countDown);
            assertSame(busy, executor.queue(1), "the busy queue stayed, and took the task");
            release.countDown();
            assertTrue(ran.await(5, TimeUnit.SECONDS));
        } finally {
            executor.shutdown();
        }
    }

    @Test void aKeyRefusesTasksBeyondItsWaitingLimit() throws Exception {
        KeyedRouteExecutor executor = new KeyedRouteExecutor("test", 2, Duration.ofSeconds(60), RouteExecutors.DEFAULT_MAX_KEYS);
        try {
            CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
            executor.execute(1, () -> {
                started.countDown();
                await(release);
            });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            executor.execute(1, () -> {});
            executor.execute(1, () -> {});
            GameRuntimeException full = assertThrows(GameRuntimeException.class, () -> executor.execute(1, () -> {}));
            assertEquals(ROUTE_EXECUTOR_OVERLOADED, full.errorCode());
            runAndWait(executor, 2); // other keys are not held up
            release.countDown();
        } finally {
            executor.shutdown();
        }
    }

    @Test void aKeyThatKeepsGoingIdleAndBusyKeepsItsOrder() throws Exception {
        // Tiny tasks submitted one by one make the queue go idle and restart over and over, while a short timeout
        // has the sweeper retire it now and then.
        KeyedRouteExecutor executor = new KeyedRouteExecutor("test", 1 << 20, Duration.ofMillis(1), RouteExecutors.DEFAULT_MAX_KEYS);
        try {
            int tasks = 50_000;
            List<Integer> ran = new CopyOnWriteArrayList<>();
            AtomicInteger running = new AtomicInteger(), overlaps = new AtomicInteger();
            CountDownLatch done = new CountDownLatch(tasks);
            for (int i = 0; i < tasks; i++) {
                int value = i;
                executor.execute(1, () -> {
                    if (running.incrementAndGet() != 1) overlaps.incrementAndGet();
                    ran.add(value);
                    running.decrementAndGet();
                    done.countDown();
                });
                if (i % 100 == 0) Thread.onSpinWait();
            }
            assertTrue(done.await(30, TimeUnit.SECONDS));
            assertEquals(0, overlaps.get());
            List<Integer> expected = new ArrayList<>(tasks);
            for (int i = 0; i < tasks; i++) expected.add(i);
            assertEquals(expected, ran);
        } finally {
            executor.shutdown();
        }
    }

    @Test void manyThreadsOnOneKeyNeverRunTwoTasksAtOnceNorLoseOne() throws Exception {
        KeyedRouteExecutor executor = new KeyedRouteExecutor("test", 1 << 20, Duration.ofMillis(1), RouteExecutors.DEFAULT_MAX_KEYS);
        int threads = 8, perThread = 20_000;
        AtomicInteger running = new AtomicInteger(), overlaps = new AtomicInteger();
        CountDownLatch done = new CountDownLatch(threads * perThread);
        try (ExecutorService submitters = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++)
                submitters.execute(() -> {
                    for (int i = 0; i < perThread; i++)
                        executor.execute(7, () -> {
                            if (running.incrementAndGet() != 1) overlaps.incrementAndGet();
                            running.decrementAndGet();
                            done.countDown();
                        });
                });
            assertTrue(done.await(30, TimeUnit.SECONDS), "every task ran");
            assertEquals(0, overlaps.get());
        } finally {
            executor.shutdown();
        }
    }

    @Test void shutdownRefusesNewKeysAndTerminatesOnceTheAcceptedTasksRan() throws Exception {
        KeyedRouteExecutor executor = new KeyedRouteExecutor("test", 16, Duration.ofSeconds(60), RouteExecutors.DEFAULT_MAX_KEYS);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger ran = new AtomicInteger();
        executor.execute(1, () -> {
            await(release);
            ran.incrementAndGet();
        });
        executor.execute(1, ran::incrementAndGet);
        runAndWait(executor, 2);   // a drained queue, retired at once on shutdown
        executor.shutdown();
        GameRuntimeException refused = assertThrows(GameRuntimeException.class, () -> executor.execute(3, () -> {}));
        assertEquals(ROUTE_EXECUTOR_CLOSED, refused.errorCode());
        assertEquals(ROUTE_EXECUTOR_CLOSED, assertThrows(GameRuntimeException.class, () -> executor.execute(1, () -> {})).errorCode());
        assertEquals(ROUTE_EXECUTOR_CLOSED, assertThrows(GameRuntimeException.class, () -> executor.handOn(2, () -> {})).errorCode());
        assertFalse(executor.awaitTermination(50, TimeUnit.MILLISECONDS), "key 1 still runs");
        release.countDown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(2, ran.get(), "every accepted task ran");
        assertEquals(0, executor.queueCount());
        assertThrows(GameRuntimeException.class, () -> executor.execute(1, () -> {}), "a drained key is refused as well");
    }

    @Test void anUnexpectedFailureCannotStrandTasksAlreadyQueued() throws Exception {
        RouteExecutor executor = RouteExecutors.virtualThreads();
        CountDownLatch release = new CountDownLatch(1), next = new CountDownLatch(1);
        executor.execute(1, () -> {
            await(release);
            throw new AssertionError("escaped task");
        });
        executor.execute(1, next::countDown);
        executor.shutdown();
        release.countDown();
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(0, next.getCount());
        assertEquals(0, executor.pending());
    }

    private static void await(CountDownLatch latch) {
        try { latch.await(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
