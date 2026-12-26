package cn.managame.benchmark.runtime;

import static cn.managame.FrameworkErrorCodes.SUCCESS;
import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.PLAYER;
import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.PLAYERS;
import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.ROLE;

import cn.managame.benchmark.CountingMetrics;
import cn.managame.benchmark.runtime.DispatchThroughputBenchmark.Buy;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.annotation.HandleMethod;
import cn.managame.runtime.dispatch.Dispatcher;
import cn.managame.runtime.dispatch.HandleContext;
import cn.managame.runtime.dispatch.HandleResult;
import cn.managame.runtime.executor.RouteExecutors;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

/** Four independent senders share the same players. Verify replies, coins and inventory each iteration. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Threads(4)
@Fork(1)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
public class StripedPurchaseBenchmark {
    private static final int WINDOW = 1024;
    private static final long INITIAL_COINS = 1_000_000_000L;
    @Param({"false", "true"}) public boolean metrics;
    @Param({"4", "8"}) public int workers;
    private final GameContext[] players = new GameContext[PLAYERS];
    private final Shop shop = new Shop();
    private final ConcurrentLinkedQueue<Sender> senders = new ConcurrentLinkedQueue<>();
    private GameRuntime runtime;
    private Dispatcher dispatcher;

    private static final class Wallet {
        long coins = INITIAL_COINS;
        final int[] items = new int[16];
    }

    @Domain(PLAYER)
    public static class Shop {
        private final Wallet[] wallets = new Wallet[PLAYERS];

        Shop() {
            for (int id = 0; id < PLAYERS; id++) wallets[id] = new Wallet();
        }

        @HandleMethod public HandleResult buy(HandleContext context, Buy buy) {
            Wallet wallet = wallets[(int) context.businessId() - 1];
            int price = buy.item() + 1;
            if (wallet.coins < price) return HandleResult.fail(10_001);
            wallet.coins -= price;
            return HandleResult.ok(++wallet.items[buy.item()]);
        }

        void verify(long submitted) {
            long purchases = 0;
            for (Wallet wallet : wallets) {
                long coins = INITIAL_COINS;
                for (int i = 0; i < wallet.items.length; i++) {
                    purchases += wallet.items[i];
                    coins -= (i + 1L) * wallet.items[i];
                }
                if (wallet.coins != coins) throw new AssertionError("Wrong balance");
            }
            if (purchases != submitted) throw new AssertionError("Purchased " + purchases + " of " + submitted);
        }
    }

    @State(Scope.Thread)
    public static class Sender implements Consumer<HandleResult> {
        private final Semaphore window = new Semaphore(WINDOW);
        private final AtomicInteger failures = new AtomicInteger();
        private long submitted;

        @Setup public void register(StripedPurchaseBenchmark benchmark) { benchmark.senders.add(this); }

        @Override public void accept(HandleResult answer) {
            if (answer.code() != SUCCESS || !(answer.data() instanceof Integer count) || count <= 0) failures.incrementAndGet();
            window.release();
        }
    }

    @Setup public void start() {
        var builder = GameRuntime.builder().businessIdDomains(List.of(PLAYER)).domain(PLAYER, RouteExecutors.striped(workers));
        if (metrics) builder.metrics(new CountingMetrics());
        runtime = builder.build();
        for (int id = 0; id < PLAYERS; id++) players[id] = GameContext.of(PLAYER, id + 1, ROLE, id + 1);
        dispatcher = Dispatcher.builder(runtime).register(List.of(shop)).build();
    }

    @Benchmark public void purchase(Sender sender) throws InterruptedException {
        sender.window.acquire();
        long number = sender.submitted++;
        int player = (int) (number % PLAYERS);
        int item = (int) (number / PLAYERS % 16);
        dispatcher.dispatch(players[player], new Buy(item), sender);
    }

    @TearDown(Level.Iteration) public void verify() throws InterruptedException {
        long submitted = 0;
        for (Sender sender : senders) {
            if (!sender.window.tryAcquire(WINDOW, 10, TimeUnit.SECONDS)) throw new AssertionError("Missing reply");
            sender.window.release(WINDOW);
            if (sender.failures.get() != 0) throw new AssertionError("Failed purchase");
            submitted += sender.submitted;
        }
        shop.verify(submitted);
    }

    @TearDown public void stop() { runtime.close(); }
}
