package cn.managame.benchmark.runtime;

import cn.managame.metrics.Counter;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.executor.RouteExecutor;
import cn.managame.runtime.executor.RouteExecutors;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/** One operation reads both pending gauges after a burst of distinct keys has drained. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Threads(1)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class PendingMetricsBenchmark implements Metrics {
    @Param({"10240", "1048576"}) public int keys;
    private GameRuntime runtime;
    private RouteExecutor executor;
    private DoubleSupplier total, maximum;

    @Override public Counter counter(String name, String... tags) { return amount -> {}; }

    @Override public Meter counter(String name, LongSupplier count, String... tags) { return () -> {}; }

    @Override public Meter gauge(String name, DoubleSupplier value, String... tags) {
        if (name.equals("managame.runtime.tasks.pending")) total = value;
        if (name.equals("managame.runtime.routes.max_pending")) maximum = value;
        return () -> {};
    }

    @Setup public void start() throws InterruptedException {
        executor = RouteExecutors.virtualThreads(4096, Duration.ofMinutes(5));
        runtime = GameRuntime.builder().domain(1, executor).metrics(this).build();
        for (int base = 0; base < keys; base += 1024) {
            int batch = Math.min(1024, keys - base);
            CountDownLatch done = new CountDownLatch(batch);
            for (int i = 0; i < batch; i++) executor.execute(base + i + 1, done::countDown);
            if (!done.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Tasks did not finish");
        }
        while (executor.pending() != 0) Thread.yield();
    }

    @Benchmark public double gauges() { return total.getAsDouble() + maximum.getAsDouble(); }

    @Benchmark public long direct() { return executor.pending() + executor.maxPending(); }

    @TearDown public void stop() {
        try {
            if (executor.routes() != keys) throw new IllegalStateException("Cached key count changed");
        } finally {
            runtime.close();
        }
    }
}
