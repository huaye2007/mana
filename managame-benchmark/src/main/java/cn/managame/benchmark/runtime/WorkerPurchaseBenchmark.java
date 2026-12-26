package cn.managame.benchmark.runtime;

import static cn.managame.FrameworkErrorCodes.SUCCESS;
import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.PLAYER;
import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.PLAYERS;
import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.ROLE;

import cn.managame.benchmark.runtime.DispatchThroughputBenchmark.Buy;
import cn.managame.benchmark.runtime.StripedPurchaseBenchmark.Shop;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.dispatch.Dispatcher;
import cn.managame.runtime.dispatch.HandleResult;
import cn.managame.runtime.executor.RouteExecutor;
import cn.managame.runtime.executor.RouteExecutors;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.ThreadParams;

/** One dispatch per purchase. Each sender observes independent completion cursors instead of contending on a semaphore. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
public class WorkerPurchaseBenchmark {
    private static final int WINDOW = 1024, STRIDE = 16;
    private final Shop shop = new Shop();
    private final GameContext[] players = new GameContext[PLAYERS];
    private final int[] worker = new int[PLAYERS];
    private final ConcurrentLinkedQueue<Sender> senders = new ConcurrentLinkedQueue<>();
    private GameRuntime runtime;
    private RouteExecutor executor;
    private Dispatcher dispatcher;
    private long[] previous;
    private long started;

    @Setup public void start(BenchmarkParams params) throws InterruptedException {
        int workers = params.getThreads();
        previous = new long[workers];
        executor = RouteExecutors.striped(workers);
        runtime = GameRuntime.builder().domain(PLAYER, executor).businessIdDomains(List.of(PLAYER)).build();
        dispatcher = Dispatcher.builder(runtime).register(List.of(shop)).build();
        var indexes = new ConcurrentHashMap<Thread, Integer>();
        var next = new AtomicInteger();
        var ready = new CountDownLatch(PLAYERS);
        for (int id = 0; id < PLAYERS; id++) {
            players[id] = GameContext.of(PLAYER, id + 1, ROLE, id + 1);
            int player = id;
            runtime.execute(players[id], _ -> {
                worker[player] = indexes.computeIfAbsent(Thread.currentThread(), _ -> next.getAndIncrement());
                ready.countDown();
            });
        }
        if (!ready.await(10, TimeUnit.SECONDS) || indexes.size() != workers) throw new AssertionError("Worker mapping failed");
    }

    @State(Scope.Thread)
    public static class Sender {
        private int[] own;
        private int index, item;
        private long submitted, limit = WINDOW;
        private AtomicLongArray replies;
        private List<Consumer<HandleResult>> callbacks;
        private volatile boolean failed;

        @Setup public void start(WorkerPurchaseBenchmark benchmark, ThreadParams thread) {
            own = IntStream.range(0, PLAYERS).filter(i -> benchmark.worker[i] == thread.getThreadIndex()).toArray();
            int workers = benchmark.previous.length;
            replies = new AtomicLongArray(workers * STRIDE);
            callbacks = IntStream.range(0, workers).mapToObj(this::callback).toList();
            benchmark.senders.add(this);
        }

        private Consumer<HandleResult> callback(int worker) {
            int slot = worker * STRIDE;
            return result -> {
                if (result.code() != SUCCESS || !(result.data() instanceof Integer count) || count <= 0) failed = true;
                // Only this worker answers for these players.
                replies.lazySet(slot, replies.getPlain(slot) + 1);
            };
        }

        private void refreshWindow() {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            do {
                long done = 0;
                for (int i = 0; i < callbacks.size(); i++) done += replies.get(i * STRIDE);
                limit = done + WINDOW;
                if (limit > submitted) return;
                if (failed || System.nanoTime() >= deadline) throw new AssertionError("Missing or failed purchase");
                Thread.onSpinWait();
            } while (true);
        }
    }

    @Benchmark @Threads(1) public void single(Sender sender) { mixed(sender); }

    @Benchmark @Threads(4) public void mixed(Sender sender) {
        int player = sender.index++;
        purchase(sender, player, PLAYERS);
    }

    @Benchmark @Threads(4) public void partitioned(Sender sender) {
        int player = sender.own[sender.index++];
        purchase(sender, player, sender.own.length);
    }

    private void purchase(Sender sender, int player, int size) {
        if (sender.submitted == sender.limit) sender.refreshWindow();
        sender.submitted++;
        dispatcher.dispatch(players[player], new Buy(sender.item), sender.callbacks.get(worker[player]));
        if (sender.index == size) {
            sender.index = 0;
            sender.item = (sender.item + 1) & 15;
        }
    }

    @Setup(Level.Iteration) public void begin() { started = System.nanoTime(); }

    @TearDown(Level.Iteration) public void verify() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (executor.pending() != 0) {
            if (System.nanoTime() >= deadline) throw new AssertionError("Workers did not finish");
            Thread.onSpinWait();
        }
        long elapsed = System.nanoTime() - started;
        long[] completed = new long[previous.length];
        long submitted = 0;
        for (Sender sender : senders) {
            long answered = 0;
            for (int i = 0; i < completed.length; i++) {
                long count = sender.replies.get(i * STRIDE);
                completed[i] += count;
                answered += count;
            }
            if (sender.failed || answered != sender.submitted) throw new AssertionError("Wrong replies");
            submitted += sender.submitted;
        }
        shop.verify(submitted);
        if (executor.completedTasks().getAsLong() != PLAYERS + submitted) throw new AssertionError("Wrong task count");
        long[] rates = new long[completed.length];
        for (int i = 0; i < rates.length; i++) rates[i] = Math.round((completed[i] - previous[i]) * 1e9 / elapsed);
        previous = completed;
        System.out.println("Completed purchases/s by worker " + Arrays.toString(rates));
    }

    @TearDown public void stop() { runtime.close(); }
}
