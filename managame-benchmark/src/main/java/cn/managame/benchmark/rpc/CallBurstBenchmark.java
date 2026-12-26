package cn.managame.benchmark.rpc;

import static cn.managame.FrameworkErrorCodes.RPC_TIMEOUT;

import cn.managame.Metadata;
import cn.managame.MetadataKey;
import cn.managame.benchmark.CountingSocketChannel;
import cn.managame.benchmark.PeerProcess;
import cn.managame.network.connection.Connection;
import cn.managame.rpc.RpcCallback;
import cn.managame.rpc.RpcNode;
import cn.managame.rpc.RpcPeer;
import cn.managame.rpc.RpcRequest;
import cn.managame.rpc.RpcResponse;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/** Requests with metadata answered on a worker. Each sample spans all callbacks in one invocation. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Threads(1)
@Fork(1)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 4, time = 1)
public class CallBurstBenchmark {
    private static final int SMALL = 64, LARGE = 65536, HOLD = 0, MIXED = -1;
    private static final Metadata ABOUT = Metadata.builder().put(MetadataKey.stringKey(1), "trace-1234567890")
            .put(MetadataKey.intKey(2), 2).put(MetadataKey.longKey(3), 123456L).build();
    private static final Duration EXPIRE = Duration.ofMillis(40);
    private final ByteBuf request = Unpooled.directBuffer(1024).writeZero(1024);
    private final EventLoopGroup loops = CountingSocketChannel.newGroup("rpc-burst");
    private AutoCloseable server;
    private RpcNode client;
    private RpcPeer peer;
    private volatile CountingSocketChannel channel;

    protected boolean otherProcess() { return false; }

    @Setup public void start() throws Exception {
        int port;
        if (otherProcess()) {
            PeerProcess world = PeerProcess.start(Server.class);
            server = world;
            port = world.port();
        } else {
            Server world = new Server();
            server = world;
            port = world.node.port();
        }
        client = RpcNode.builder().nodeId(2).bootstrap(new Bootstrap().group(loops)
                .channelFactory(() -> channel = new CountingSocketChannel())
                .option(ChannelOption.SO_RCVBUF, 128 * 1024)).start();
        peer = client.createPeer(1, new InetSocketAddress("127.0.0.1", port));
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!peer.isConnected()) {
            if (System.nanoTime() > until) throw new IllegalStateException("No connection");
            Thread.sleep(5);
        }
    }

    @TearDown public void stop() throws Exception {
        client.close();
        server.close();
        loops.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
        request.release();
    }

    @Benchmark @Threads(16) public void callers16() throws Exception { send(1, SMALL, false); }
    @Benchmark @Threads(32) public void callers32() throws Exception { send(1, SMALL, false); }
    @Benchmark public void largeReplies() throws Exception { send(128, LARGE, false); }
    /** A small response behind eight large responses on the same connection and worker. */
    @Benchmark public void mixedReplies() throws Exception { send(9, MIXED, false); }
    @Benchmark public void slowReader() throws Exception { send(128, LARGE, true); }
    @Benchmark public void timeouts() throws Exception { send(1024, HOLD, false); }

    private void send(int count, int size, boolean pause) throws Exception {
        CountDownLatch done = new CountDownLatch(count);
        AtomicInteger failures = new AtomicInteger();
        RpcCallback callback = (sent, answer) -> {
            if (size == HOLD ? answer.code() != RPC_TIMEOUT :
                    !answer.isSuccess() || answer.body().readableBytes() != sent.command() || answer.metadata().isEmpty())
                failures.incrementAndGet();
            done.countDown();
        };
        Duration timeout = size == HOLD ? EXPIRE : RpcNode.DEFAULT_TIMEOUT;
        if (pause) channel.config().setAutoRead(false);
        try {
            for (int i = 0; i < count; i++) {
                int bytes = size == MIXED ? (i == count - 1 ? SMALL : LARGE) : size;
                peer.call(RpcRequest.of(bytes, i, (byte) 1, 123456, ABOUT, request.retainedDuplicate()), timeout, callback);
            }
            if (pause) Thread.sleep(10);
        } finally {
            if (pause) channel.config().setAutoRead(true);
        }
        if (!done.await(10, TimeUnit.SECONDS) || failures.get() != 0)
            throw new IllegalStateException(failures.get() + " failed and " + done.getCount() + " unfinished calls");
    }

    public static final class Server implements AutoCloseable {
        private final ExecutorService worker = Executors.newSingleThreadExecutor();
        private final ByteBuf body = Unpooled.directBuffer(LARGE).writeZero(LARGE);
        private final RpcNode node = RpcNode.builder().nodeId(1).listen(new InetSocketAddress("127.0.0.1", 0))
                .handler(this::handle).start();

        private void handle(RpcPeer peer, Connection connection, Object msg) {
            RpcRequest request = (RpcRequest) msg;
            int size = request.command(), id = request.requestId();
            if (size == HOLD) return;
            Metadata metadata = request.metadata();
            worker.execute(() -> peer.reply(connection, RpcResponse.of(id, metadata, body.retainedSlice(0, size))));
        }

        @Override public void close() {
            node.close();
            worker.close();
            body.release();
        }

        public static void main(String[] args) throws Exception {
            Server server = new Server();
            PeerProcess.serve(server, server.node.port());
        }
    }
}
