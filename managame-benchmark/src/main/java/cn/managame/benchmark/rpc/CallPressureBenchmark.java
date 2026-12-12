package cn.managame.benchmark.rpc;

import cn.managame.rpc.RpcCallback;
import cn.managame.rpc.RpcRequest;
import io.netty.buffer.Unpooled;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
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

/** Uneven route keys and slow calls sharing a peer with fast ones, over real loopback connections. */
@Fork(1)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
public class CallPressureBenchmark {
    @State(Scope.Thread)
    public static class Keys {
        long next;
    }

    @State(Scope.Benchmark)
    public static class Routes {
        @Param({"0", "10"})
        public int fixedLowBits;
        private RpcFixture fixture;
        private final Semaphore inFlight = new Semaphore(1024);
        private final AtomicInteger failed = new AtomicInteger();
        private final RpcCallback done = (request, response) -> {
            if (!response.isSuccess()) failed.incrementAndGet();
            inFlight.release();
        };

        @Setup public void start() throws Exception { fixture = new RpcFixture(64, 4, false); }

        @TearDown(Level.Iteration) public void settle() throws InterruptedException {
            inFlight.acquire(1024);
            inFlight.release(1024);
            if (failed.get() != 0) throw new IllegalStateException(failed.get() + " calls failed");
        }

        @TearDown public void stop() { fixture.close(); }
    }

    @Benchmark @Threads(4) @BenchmarkMode(Mode.Throughput) @OutputTimeUnit(TimeUnit.SECONDS)
    public void route(Routes routes, Keys keys) throws InterruptedException {
        routes.inFlight.acquire();
        long key = (keys.next++ << routes.fixedLowBits) + 1;
        routes.fixture.peer.call(routes.fixture.request(key), routes.done);
    }

    @State(Scope.Benchmark)
    public static class Waiting {
        @Param({"0", "3072", "4095"})
        public int occupied;
        private RpcFixture fixture;

        @Setup public void start() throws Exception {
            fixture = new RpcFixture(64, 1, false);
            for (int i = 0; i < occupied; i++)
                fixture.peer.call(RpcRequest.of(RpcFixture.HOLD, Unpooled.EMPTY_BUFFER), Duration.ofMinutes(5), (r, s) -> {});
            check();
        }

        @TearDown(Level.Iteration) public void check() {
            if (fixture.peer.pendingCount() != occupied) throw new IllegalStateException("The pending load changed");
        }

        @TearDown public void stop() { fixture.close(); }
    }

    @Benchmark @Threads(1) @BenchmarkMode(Mode.SampleTime) @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public int roundTrip(Waiting waiting) throws Exception {
        CompletableFuture<Integer> answer = new CompletableFuture<>();
        waiting.fixture.peer.call(waiting.fixture.request(0), (request, response) -> answer.complete(response.code()));
        int code = answer.get();
        if (code != 0) throw new IllegalStateException("Call failed with code " + code);
        return code;
    }
}
