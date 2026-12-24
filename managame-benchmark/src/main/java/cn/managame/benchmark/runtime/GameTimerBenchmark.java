package cn.managame.benchmark.runtime;

import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.executor.RouteExecutors;
import cn.managame.runtime.time.GameTime;
import cn.managame.runtime.timer.GameTimer;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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

/** Ordinary registration and cancellation, then an explicit clock change with many live deadlines. */
@State(Scope.Benchmark)
@Threads(1)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class GameTimerBenchmark {
    private static final GameContext ROUTE = GameContext.of(1, 7);
    private static final Duration HOUR = Duration.ofHours(1), STEP = Duration.ofMinutes(1);
    private Clock original;
    private GameRuntime runtime;
    private GameTimer timer;

    @Setup public void start() {
        original = GameTime.clock();
        runtime = GameRuntime.builder().domain(1, RouteExecutors.striped(1)).build();
        timer = new GameTimer(runtime);
    }

    @TearDown public void stop() {
        timer.close();
        runtime.close();
        GameTime.setClock(original);
    }

    @Benchmark @BenchmarkMode(Mode.Throughput) @OutputTimeUnit(TimeUnit.SECONDS)
    public boolean scheduleAndCancel() {
        return timer.after(ROUTE, HOUR, context -> {}).cancel();
    }

    @State(Scope.Benchmark)
    public static class Deadlines {
        @Param({"10240", "1048576"}) public int timers;
        @Param({"fixed", "running"}) public String clock;

        @Setup public void fill(GameTimerBenchmark benchmark) {
            if (clock.equals("fixed")) GameTime.setClock(Clock.fixed(GameTime.clock().instant(), GameTime.zone()));
            long first = GameTime.currentTimeMillis() + Duration.ofDays(365).toMillis();
            for (int i = 0; i < timers; i++) benchmark.timer.at(ROUTE, first + i, context -> {});
        }
    }

    /** One sample ends when the newly due task runs, including the wheel's rescheduling pass and ticks. */
    @Benchmark @BenchmarkMode(Mode.AverageTime) @OutputTimeUnit(TimeUnit.MILLISECONDS)
    public void advance(Deadlines deadlines) throws InterruptedException {
        CountDownLatch fired = new CountDownLatch(1);
        timer.at(ROUTE, GameTime.currentTimeMillis() + STEP.toMillis(), context -> fired.countDown());
        GameTime.advance(STEP);
        if (!fired.await(30, TimeUnit.SECONDS)) throw new IllegalStateException("Deadline missed after a clock change");
    }
}
