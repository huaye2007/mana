package cn.managame.benchmark.runtime;

import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameTask;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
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
import org.openjdk.jmh.infra.Blackhole;

/** Half of all requests go to one percent of players. Blocking is independent of the chosen player. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Threads(32)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class MixedLoadBenchmark {
    private static final int PLAYER = 1, PLAYERS = 1000, HOT = PLAYERS / 100;
    @Param({"virtualThreads", "striped"}) public String executor;
    @Param({"false", "true"}) public boolean slowQueue;
    private final GameContext[] players = new GameContext[PLAYERS];
    private GameRuntime runtime;

    @Setup public void start() {
        GameRuntime.Builder builder = GameRuntime.builder().domain(PLAYER, ExecuteThroughputBenchmark.executor(executor));
        if (slowQueue) builder.slowQueue(Duration.ofSeconds(10));
        runtime = builder.build();
        for (int i = 0; i < PLAYERS; i++) players[i] = GameContext.of(PLAYER, i + 1);
    }

    @TearDown public void stop() { runtime.close(); }

    private GameContext player() {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        return players[random.nextBoolean() ? random.nextInt(HOT) : random.nextInt(HOT, PLAYERS)];
    }

    /** One outstanding request per sender. The sample includes service time and waking the sender. */
    @Benchmark public void roundTrip() throws InterruptedException {
        boolean blocks = ThreadLocalRandom.current().nextInt(20) == 0;
        CountDownLatch done = new CountDownLatch(1);
        runtime.execute(player(), context -> {
            if (blocks) Thread.sleep(10);
            else Blackhole.consumeCPU(512);
            done.countDown();
        });
        finish(done);
    }

    /** The same key distribution without sleeps, to measure the clock reads and captured submission time. */
    @Benchmark @Threads(4) @OperationsPerInvocation(PLAYERS)
    @BenchmarkMode(Mode.Throughput) @OutputTimeUnit(TimeUnit.SECONDS)
    public void queueTiming() throws InterruptedException {
        CountDownLatch done = new CountDownLatch(PLAYERS);
        GameTask<GameContext> task = context -> done.countDown();
        for (int i = 0; i < PLAYERS; i++) runtime.execute(player(), task);
        finish(done);
    }

    private static void finish(CountDownLatch done) throws InterruptedException {
        if (!done.await(10, TimeUnit.SECONDS)) throw new IllegalStateException(done.getCount() + " tasks did not finish");
    }
}
