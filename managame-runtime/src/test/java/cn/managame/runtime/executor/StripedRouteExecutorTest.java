package cn.managame.runtime.executor;

import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_CLOSED;
import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_OVERLOADED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.IdLayout;
import cn.managame.runtime.GameRuntimeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StripedRouteExecutorTest {
    @Test void interruptsDoNotLeakToTheNextTaskAndUnusedThreadsTerminate() throws Exception {
        RouteExecutor executor = RouteExecutors.striped(4);
        List<Boolean> interrupted = new ArrayList<>();
        try {
            executor.execute(1, () -> Thread.currentThread().interrupt());
            executor.execute(1, () -> interrupted.add(Thread.currentThread().isInterrupted()));
        } finally {
            executor.shutdown();
            executor.shutdown();
        }
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(List.of(false), interrupted);
        assertEquals(2, executor.completedTasks().getAsLong());
    }

    @Test void handoffsKeepTheirPlacePastTheLimitAndAcrossChunks() throws Exception {
        RouteExecutor executor = RouteExecutors.striped(1, 1);
        CountDownLatch running = new CountDownLatch(1);
        Semaphore release = new Semaphore(0);
        List<Integer> order = new ArrayList<>();
        try {
            executor.execute(1, () -> {
                running.countDown();
                release.acquireUninterruptibly();
            });
            assertTrue(running.await(5, TimeUnit.SECONDS));
            executor.execute(1, () -> order.add(0));
            assertEquals(ROUTE_EXECUTOR_OVERLOADED, assertThrows(GameRuntimeException.class,
                    () -> executor.execute(2, () -> {})).errorCode());
            for (int i = 1; i < 4096; i++) {
                int value = i;
                executor.handOn(1, () -> order.add(value));
            }
            assertEquals(ROUTE_EXECUTOR_OVERLOADED, assertThrows(GameRuntimeException.class,
                    () -> executor.execute(2, () -> {})).errorCode());
            assertEquals(4097, executor.pending());
            assertEquals(4097, executor.maxPending());
            assertEquals(0, executor.completedTasks().getAsLong());
            executor.shutdown();
            assertFalse(executor.awaitTermination(0, TimeUnit.SECONDS));
            assertEquals(ROUTE_EXECUTOR_CLOSED, assertThrows(GameRuntimeException.class,
                    () -> executor.handOn(1, () -> {})).errorCode());
        } finally {
            release.release();
            executor.shutdown();
        }
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(4096, order.size());
        for (int i = 0; i < order.size(); i++) assertEquals(i, order.get(i));
        assertEquals(0, executor.pending());
        assertEquals(4097, executor.completedTasks().getAsLong());
    }

    @Test void aFullChunkDoesNotGiveTheNextChunkAnotherWaitingLimit() throws Exception {
        RouteExecutor executor = RouteExecutors.striped(1, 1023);
        CountDownLatch running = new CountDownLatch(1);
        Semaphore release = new Semaphore(0);
        try {
            executor.execute(1, () -> {
                running.countDown();
                release.acquireUninterruptibly();
            });
            assertTrue(running.await(5, TimeUnit.SECONDS));
            for (int i = 0; i < 1023; i++) executor.execute(2, () -> {});
            assertEquals(ROUTE_EXECUTOR_OVERLOADED, assertThrows(GameRuntimeException.class,
                    () -> executor.execute(3, () -> {})).errorCode());
            executor.handOn(4, () -> {});
            assertEquals(ROUTE_EXECUTOR_OVERLOADED, assertThrows(GameRuntimeException.class,
                    () -> executor.execute(5, () -> {})).errorCode());
            assertEquals(1025, executor.pending());
        } finally {
            release.release();
            executor.shutdown();
        }
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(1025, executor.completedTasks().getAsLong());
    }

    @Test void concurrentSendersKeepTheirOrderOnOneWorker() throws Exception {
        RouteExecutor executor = RouteExecutors.striped(1);
        int tasks = 4096;
        List<Sender> senders = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(8)) {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                Sender sender = new Sender();
                senders.add(sender);
                results.add(pool.submit(() -> {
                    for (int n = 0; n < tasks; n++) executor.execute(7, sender.task(n));
                }));
            }
            for (var result : results) result.get(10, TimeUnit.SECONDS);
        } finally {
            executor.shutdown();
        }
        assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        for (Sender sender : senders) sender.verify(tasks);
        assertEquals((long) senders.size() * tasks, executor.completedTasks().getAsLong());
    }

    @Test void repeatedIdleWakeupsAndAnEscapedFailureDoNotStrandTasks() throws Exception {
        RouteExecutor executor = RouteExecutors.striped(2);
        Semaphore done = new Semaphore(0);
        try {
            executor.execute(1, () -> { throw new AssertionError("escaped task"); });
            for (int i = 0; i < 4095; i++) {
                executor.execute(1, done::release);
                assertTrue(done.tryAcquire(5, TimeUnit.SECONDS));
            }
        } finally {
            executor.shutdown();
        }
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(4096, executor.completedTasks().getAsLong());
    }

    @Test void workerParksAfterABurstAndWakesAcrossAChunkBoundary() throws Exception {
        RouteExecutor executor = RouteExecutors.striped(1);
        var worker = new CompletableFuture<Thread>();
        var resumed = new CompletableFuture<Thread>();
        Semaphore release = new Semaphore(0);
        try {
            executor.execute(1, release::acquireUninterruptibly);
            for (int i = 1; i < 1023; i++) executor.execute(1, () -> {});
            executor.execute(1, () -> worker.complete(Thread.currentThread()));
            release.release();
            Thread thread = worker.get(5, TimeUnit.SECONDS);
            awaitParked(thread);
            assertEquals(1024, executor.completedTasks().getAsLong());
            assertEquals(0, executor.pending());

            executor.handOn(1, () -> resumed.complete(Thread.currentThread()));
            assertEquals(thread, resumed.get(5, TimeUnit.SECONDS));
            awaitParked(thread);
        } finally {
            release.release();
            executor.shutdown();
        }
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(1025, executor.completedTasks().getAsLong());
    }

    private static void awaitParked(Thread worker) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.getState() != Thread.State.WAITING && System.nanoTime() < deadline) Thread.sleep(1);
        assertEquals(Thread.State.WAITING, worker.getState());
    }

    @Test void shutdownRacingWithSubmissionsDrainsExactlyTheAcceptedPrefix() throws Exception {
        for (int round = 0; round < 20; round++) {
            RouteExecutor executor = RouteExecutors.striped(1);
            CountDownLatch closing = new CountDownLatch(1);
            int closeAt = round % 2 == 0 ? 0 : 1023;
            List<Sender> senders = List.of(new Sender(), new Sender(), new Sender(), new Sender());
            try (var pool = Executors.newFixedThreadPool(4)) {
                List<Future<Integer>> results = new ArrayList<>();
                for (Sender sender : senders)
                    results.add(pool.submit(() -> sender.sendUntilClosed(executor, closing, closeAt)));
                assertTrue(closing.await(5, TimeUnit.SECONDS));
                executor.shutdown();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
                int accepted = 0;
                for (int i = 0; i < senders.size(); i++) {
                    int count = results.get(i).get(5, TimeUnit.SECONDS);
                    senders.get(i).verify(count);
                    accepted += count;
                }
                assertEquals(accepted, executor.completedTasks().getAsLong());
                assertEquals(0, executor.pending());
            } finally {
                executor.shutdown();
            }
        }
    }

    private static final class Sender {
        private int next;
        private boolean outOfOrder;

        Runnable task(int value) {
            return () -> { if (next++ != value) outOfOrder = true; };
        }

        int sendUntilClosed(RouteExecutor executor, CountDownLatch closing, int closeAt) {
            for (int n = 0; n < 8192; n++) {
                if (n == closeAt) closing.countDown();
                try {
                    executor.handOn(1, task(n));
                } catch (GameRuntimeException closed) {
                    assertEquals(ROUTE_EXECUTOR_CLOSED, closed.errorCode());
                    return n;
                }
            }
            return 8192;
        }

        void verify(int accepted) {
            assertFalse(outOfOrder);
            assertEquals(accepted, next);
        }
    }

    @Test void idsFromOneServerSpreadAcrossThreadsEvenWhenOnlyOneFieldChanges() throws Exception {
        IdLayout layout = IdLayout.DEFAULT;
        int tickShift = layout.dataBits() + layout.sequenceBits();
        long base = (30_000_000_000L << tickShift) | 1L;
        checkDistribution(base, layout.dataBits(), 8);  // one tick, different sequences
        checkDistribution(base, tickShift, 8);          // one id per tick
        checkDistribution(base, layout.dataBits(), 7);
    }

    private static void checkDistribution(long base, int shift, int threads) throws Exception {
        RouteExecutor executor = RouteExecutors.striped(threads);
        Map<Thread, AtomicInteger> counts = new ConcurrentHashMap<>();
        Runnable recordThread = () -> counts.computeIfAbsent(Thread.currentThread(), _ -> new AtomicInteger()).incrementAndGet();
        try {
            for (long i = 0; i < 1024; i++) executor.execute(base + (i << shift), recordThread);
        } finally {
            executor.shutdown();
        }
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        assertEquals(threads, counts.size());
        assertEquals(1024, executor.completedTasks().getAsLong());
        assertEquals(1024, counts.values().stream().mapToInt(AtomicInteger::get).sum());
        for (AtomicInteger count : counts.values()) assertTrue(count.get() < 2 * 1024 / threads, counts::toString);
    }
}
