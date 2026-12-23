package cn.managame.runtime.executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Collections;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class PendingTasksTest {
    private static void waitFor(CountDownLatch release) {
        try { release.await(); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    @Test void onlyTheOtherGaugeCanReuseAScanOnEitherExecutor() throws Exception {
        checkReadings(RouteExecutors.virtualThreads());
        checkReadings(RouteExecutors.striped(1));
    }

    private static void checkReadings(RouteExecutor executor) throws Exception {
        AtomicLong now = new AtomicLong();
        PendingTasks readings = new PendingTasks(executor, now::get);
        CountDownLatch release = new CountDownLatch(1);
        try {
            assertEquals(0, readings.maximum());
            executor.execute(7, () -> waitFor(release));
            assertTrue(readings.hasPending(), "shutdown ignores the cached zero");
            assertEquals(1, executor.pending());
            now.set(TimeUnit.MILLISECONDS.toNanos(9));
            assertEquals(0, readings.total(), "maximum first, then total");
            assertEquals(1, readings.total(), "the pair was consumed");
            executor.execute(7, () -> {});
            assertEquals(2, executor.maxPending());
            assertEquals(1, readings.maximum(), "total first, then maximum");
            assertEquals(2, readings.maximum());
            executor.execute(7, () -> {});
            assertEquals(3, readings.maximum(), "same gauge twice reads live state");
            executor.execute(7, () -> {});
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(10));
            assertEquals(4, readings.total(), "the previous sample has expired");
        } finally {
            release.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
        assertFalse(readings.hasPending(), "shutdown ignores the cached nonzero count");
    }

    @Test void concurrentCollectorsCanReuseTheSameReadingOnlyOnce() throws Exception {
        RouteExecutor executor = RouteExecutors.virtualThreads();
        PendingTasks readings = new PendingTasks(executor, () -> 0);
        CountDownLatch release = new CountDownLatch(1);
        try {
            assertEquals(0, readings.total());
            executor.execute(7, () -> waitFor(release));
            try (var pool = Executors.newFixedThreadPool(4)) {
                Callable<Long> read = readings::maximum;
                var results = pool.invokeAll(Collections.nCopies(4, read));
                long sum = 0;
                for (var result : results) sum += result.get();
                assertEquals(3, sum, "only one collector saw the old maximum of zero");
            }
        } finally {
            release.countDown();
            executor.shutdown();
            assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
        }
    }
}
