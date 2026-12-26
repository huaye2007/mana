package cn.managame.benchmark.runtime;

import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_OVERLOADED;

import cn.managame.IdLayout;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameRuntimeException;
import cn.managame.runtime.GameTask;
import cn.managame.runtime.executor.RouteExecutors;
import cn.managame.runtime.timer.GameTimer;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.Blackhole;

/** Each producer waits for its burst to finish. Throughput counts tasks, latency counts whole round trips or bursts. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Threads(1)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class RouteLoadBenchmark {
    private static final int PLAYER = 1, LIMITED = 2, BATCH = 1024;
    private static final GameContext HOT = GameContext.of(PLAYER, 1), FULL = GameContext.of(LIMITED, 1);
    @Param({"virtualThreads", "striped"})
    public String executor;
    private final GameContext[] players = new GameContext[BATCH];
    private GameRuntime runtime;
    private GameTimer timer;
    private final AtomicLong next = new AtomicLong(1);

    @Setup public void start() {
        int threads = Runtime.getRuntime().availableProcessors();
        boolean striped = executor.equals("striped");
        // A short idle timeout keeps the stream of new keys bounded.
        runtime = GameRuntime.builder()
                .domain(PLAYER, striped ? RouteExecutors.striped(threads) : RouteExecutors.virtualThreads(4096, Duration.ofMillis(50)))
                .domain(LIMITED, striped ? RouteExecutors.striped(threads, 1) : RouteExecutors.virtualThreads(1, Duration.ofSeconds(60)))
                .build();
        timer = new GameTimer(runtime);
        int dataBits = IdLayout.DEFAULT.dataBits();
        for (int i = 0; i < players.length; i++) players[i] = GameContext.of(PLAYER, ((long) i << dataBits) | 1);
    }

    @TearDown public void stop() {
        timer.close();
        runtime.close();
    }

    /** Include small tasks where waking workers may cost more than the work itself. */
    @State(Scope.Benchmark)
    public static class Work {
        @Param({"512", "8192"})
        public int tokens;
    }

    /** Identical CPU work on one route or on distinct IDs made in the same tick by one generator. */
    @Benchmark @OperationsPerInvocation(BATCH)
    public void hotKey(Work work) throws InterruptedException { burst(true, work.tokens); }

    @Benchmark @OperationsPerInvocation(BATCH)
    public void snowflake(Work work) throws InterruptedException { burst(false, work.tokens); }

    private void burst(boolean hot, int tokens) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(BATCH);
        GameTask<GameContext> task = context -> {
            Blackhole.consumeCPU(tokens);
            done.countDown();
        };
        for (GameContext player : players) runtime.execute(hot ? HOT : player, task);
        finish(done);
    }

    /** One task per previously unseen route, including context creation and concurrent removal of idle queues. */
    @Benchmark @OperationsPerInvocation(BATCH)
    public void newKeys() throws InterruptedException {
        long first = next.getAndAdd(BATCH);
        CountDownLatch done = new CountDownLatch(BATCH);
        GameTask<GameContext> task = context -> done.countDown();
        for (int i = 0; i < BATCH; i++) runtime.execute(GameContext.of(PLAYER, first + i), task);
        finish(done);
    }

    /** Four producers concurrently register distinct keys on the same domain. */
    @Benchmark @Threads(4) @OperationsPerInvocation(BATCH)
    public void concurrentNewKeys() throws InterruptedException { newKeys(); }

    /** One blocked task and one waiting fill the route before the handoffs arrive. */
    @Benchmark @OperationsPerInvocation(BATCH)
    public void handOnFull() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1), done = new CountDownLatch(BATCH);
        GameTask<GameContext> task = context -> done.countDown();
        runtime.handOn(FULL, context -> release.await());
        try {
            runtime.handOn(FULL, context -> {});
            for (int i = 0; i < BATCH; i++) runtime.handOn(FULL, task);
        } finally {
            release.countDown();
        }
        finish(done);
    }

    /** Fill a route, observe a refusal, drain it and complete a fresh request through normal admission. */
    @Benchmark @BenchmarkMode(Mode.SampleTime) @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public void overloadRecovery() throws InterruptedException {
        CountDownLatch release = new CountDownLatch(1), drained = new CountDownLatch(1), done = new CountDownLatch(1);
        runtime.execute(FULL, context -> release.await());
        try {
            runtime.handOn(FULL, context -> drained.countDown());
            try {
                runtime.execute(FULL, context -> {});
                throw new IllegalStateException("Full route accepted another request");
            } catch (GameRuntimeException refused) {
                if (refused.errorCode() != ROUTE_EXECUTOR_OVERLOADED) throw refused;
            }
        } finally {
            release.countDown();
        }
        finish(drained);
        runtime.execute(FULL, context -> done.countDown());
        finish(done);
    }

    /** A single outstanding task, including the wake-up of its caller. */
    @Benchmark @BenchmarkMode(Mode.SampleTime) @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public void roundTrip() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(1);
        runtime.execute(HOT, context -> done.countDown());
        finish(done);
    }

    /** Time from scheduling the first immediately due timer to the last task, including the wheel tick. */
    @Benchmark @BenchmarkMode(Mode.SampleTime) @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public void timerBurst() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(BATCH);
        GameTask<GameContext> task = context -> done.countDown();
        for (GameContext player : players) timer.after(player, Duration.ZERO, task);
        finish(done);
    }

    private static void finish(CountDownLatch done) throws InterruptedException {
        if (!done.await(10, TimeUnit.SECONDS)) throw new IllegalStateException(done.getCount() + " tasks did not finish");
    }
}
