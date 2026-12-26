package cn.managame.benchmark.runtime;

import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.PLAYER;
import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.PLAYERS;

import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameTask;
import cn.managame.runtime.executor.RouteExecutor;
import cn.managame.runtime.executor.RouteExecutors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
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

/** Sixteen senders each wait for their own burst. Throughput counts completed tasks across all workers. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Threads(16)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class ExecutionScalingBenchmark {
    private static final int BATCH = 256;
    @Param({"1", "2", "4", "8", "virtual"}) public String workers;
    private final Semaphore shared = new Semaphore(16 * BATCH);
    private final GameContext[] players = new GameContext[PLAYERS];
    private RouteExecutor executor;
    private GameRuntime runtime;

    @Setup public void start() {
        executor = workers.equals("virtual") ? RouteExecutors.virtualThreads() : RouteExecutors.striped(Integer.parseInt(workers));
        runtime = GameRuntime.builder().domain(PLAYER, executor).build();
        for (int i = 0; i < PLAYERS; i++) players[i] = GameContext.of(PLAYER, i + 1);
    }

    @TearDown public void stop() {
        runtime.close();
        if (shared.availablePermits() != 16 * BATCH) throw new IllegalStateException("Incomplete burst");
    }

    /** Queue and worker cost without context binding or interceptors. */
    @Benchmark @OperationsPerInvocation(BATCH)
    public void executorOnly(ExecuteThroughputBenchmark.Player player) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(BATCH);
        Runnable task = done::countDown;
        for (int i = 0; i < BATCH; i++) executor.execute(players[player.next()].routeKey(), task);
        finish(done);
    }

    @Benchmark @OperationsPerInvocation(BATCH)
    public void execute(ExecuteThroughputBenchmark.Player player) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(BATCH);
        GameTask<GameContext> task = context -> done.countDown();
        for (int i = 0; i < BATCH; i++) runtime.execute(players[player.next()], task);
        finish(done);
    }

    /** The same bursts, with one extra acquire and release per task on the shared window. */
    @Benchmark @OperationsPerInvocation(BATCH)
    public void executeShared(ExecuteThroughputBenchmark.Player player) throws InterruptedException {
        CountDownLatch done = new CountDownLatch(BATCH);
        GameTask<GameContext> task = context -> {
            shared.release();
            done.countDown();
        };
        for (int i = 0; i < BATCH; i++) {
            shared.acquire();
            runtime.execute(players[player.next()], task);
        }
        finish(done);
    }

    private static void finish(CountDownLatch done) throws InterruptedException {
        if (!done.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Tasks did not finish");
    }
}
