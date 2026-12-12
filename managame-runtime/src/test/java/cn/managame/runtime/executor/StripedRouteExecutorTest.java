package cn.managame.runtime.executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.IdLayout;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class StripedRouteExecutorTest {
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
        assertEquals(1024, counts.values().stream().mapToInt(AtomicInteger::get).sum());
        for (AtomicInteger count : counts.values()) assertTrue(count.get() < 2 * 1024 / threads, counts::toString);
    }
}
