package cn.managame.benchmark.runtime;

import static cn.managame.FrameworkErrorCodes.SUCCESS;

import cn.managame.metrics.Metrics;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.annotation.HandleMethod;
import cn.managame.runtime.dispatch.Dispatcher;
import cn.managame.runtime.dispatch.HandleInterceptor;
import cn.managame.runtime.dispatch.HandleResult;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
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

/**
 * Player requests answered per second through the Dispatcher, as a gateway hands them over: four threads dispatch
 * decoded messages from the players of one domain to an annotated handler, whose answer comes back through the
 * answer callback, sharing a window of requests not yet answered. A request that fails fails the benchmark.
 * {@code dispatchIntercepted} dispatches the same messages through a Dispatcher with one interceptor that does nothing,
 * the cost of having interceptors around handlers.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Threads(4)
@Fork(1)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
public class DispatchThroughputBenchmark {
    static final int PLAYER = ExecuteThroughputBenchmark.PLAYER, PLAYERS = ExecuteThroughputBenchmark.PLAYERS, GUILD = 2;
    @Param({"virtualThreads", "striped"})
    public String executor;
    @Param({"4096"})
    public int window;
    private final GameContext[] players = new GameContext[PLAYERS];
    private final AtomicLong failures = new AtomicLong();
    private GameRuntime runtime;
    private Dispatcher dispatcher, intercepted, oneWay;
    private Semaphore inFlight;
    private Consumer<HandleResult> onAnswer;

    public record Buy(int item) {}
    public record Donate(long guildId) {}
    public record Standings(int page) {}

    @Domain(PLAYER)
    public static class Shop {
        @HandleMethod public HandleResult buy(Buy buy) { return HandleResult.ok(buy.item()); }
    }

    @Domain(PLAYER)
    public class OneWayShop {
        @HandleMethod public HandleResult buy(Buy buy) {
            HandleResult result = HandleResult.ok(buy.item());
            inFlight.release();
            return result;
        }
    }

    @Domain(value = GUILD, routeKey = 1)
    public static class Guild {
        @HandleMethod public HandleResult standings(Standings standings) { return HandleResult.ok(standings.page()); }
        @HandleMethod(routeKey = "guildId") public HandleResult donate(Donate donate) { return HandleResult.ok(donate.guildId()); }
    }

    @Setup(Level.Trial) public void start() {
        inFlight = new Semaphore(window);
        onAnswer = result -> {
            if (result.code() != SUCCESS) failures.incrementAndGet();
            inFlight.release();
        };
        runtime = GameRuntime.builder()
                .domain(PLAYER, ExecuteThroughputBenchmark.executor(executor))
                .domain(GUILD, ExecuteThroughputBenchmark.executor(executor))
                .businessIdDomains(List.of(PLAYER))
                .metrics(metrics())
                .build();
        dispatcher = Dispatcher.builder(runtime).register(List.of(new Shop(), new Guild())).build();
        oneWay = Dispatcher.builder(runtime).register(List.of(new OneWayShop())).build();
        intercepted = Dispatcher.builder(runtime).intercept(List.of(new HandleInterceptor() {})).register(List.of(new Shop(), new Guild())).build();
        for (int id = 0; id < PLAYERS; id++) players[id] = GameContext.of(PLAYER, id + 1, ExecuteThroughputBenchmark.ROLE, id + 1);
    }

    @TearDown(Level.Iteration) public void settle() throws InterruptedException {
        inFlight.acquire(window);
        inFlight.release(window);
        if (failures.get() > 0) throw new IllegalStateException(failures.get() + " requests failed");
    }

    @TearDown(Level.Trial) public void stop() { runtime.close(); }

    /** Where the runtime reports; here nowhere. */
    protected Metrics metrics() { return Metrics.noop(); }

    @Benchmark public void dispatch(ExecuteThroughputBenchmark.Player player) throws InterruptedException {
        inFlight.acquire();
        int id = player.next();
        dispatcher.dispatch(players[id], new Buy(id), onAnswer);
    }

    /** Same message and result, with the handler releasing the window because the sender supplied no callback. */
    @Benchmark public void dispatchOneWay(ExecuteThroughputBenchmark.Player player) throws InterruptedException {
        inFlight.acquire();
        int id = player.next();
        oneWay.dispatch(players[id], new Buy(id));
    }

    @Benchmark public void dispatchIntercepted(ExecuteThroughputBenchmark.Player player) throws InterruptedException {
        inFlight.acquire();
        int id = player.next();
        intercepted.dispatch(players[id], new Buy(id), onAnswer);
    }

    /** All pages of the standings share the fixed route on the handler class. */
    @Benchmark public void dispatchFixed(ExecuteThroughputBenchmark.Player player) throws InterruptedException {
        inFlight.acquire();
        int id = player.next();
        dispatcher.dispatch(players[id], new Standings(id), onAnswer);
    }

    /** A member of the message overrides the fixed key on the same class. */
    @Benchmark public void dispatchByMember(ExecuteThroughputBenchmark.Player player) throws InterruptedException {
        inFlight.acquire();
        int id = player.next();
        dispatcher.dispatch(players[id], new Donate(id + 1), onAnswer);
    }
}
