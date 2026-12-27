package cn.managame.benchmark.runtime;

import static cn.managame.FrameworkErrorCodes.SUCCESS;
import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.PLAYER;
import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.PLAYERS;
import static cn.managame.benchmark.runtime.ExecuteThroughputBenchmark.ROLE;

import cn.managame.benchmark.CountingSocketChannel;
import cn.managame.benchmark.PeerProcess;
import cn.managame.benchmark.runtime.DispatchThroughputBenchmark.Buy;
import cn.managame.network.connection.Connection;
import cn.managame.network.connection.ConnectionHandler;
import cn.managame.network.connection.WriteStatus;
import cn.managame.network.netty.ConnectionInitializer;
import cn.managame.network.netty.NetworkClient;
import cn.managame.network.netty.NetworkHandlers;
import cn.managame.network.netty.NetworkServer;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.dispatch.Dispatcher;
import cn.managame.runtime.executor.RouteExecutors;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.EventLoopGroup;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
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
import org.openjdk.jmh.infra.ThreadParams;

/** Four loopback connections, each driving its own players through the same shop as StripedPurchaseBenchmark. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Threads(4)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class PurchaseTcpBenchmark {
    private static final int CLIENTS = 4, PER_CLIENT = PLAYERS / CLIENTS, WINDOW = 256;
    private final Client[] clients = new Client[CLIENTS];
    private EventLoopGroup group;
    private Server server;
    private PeerProcess peer;

    protected boolean otherProcess() { return false; }

    @Setup public void start() throws Exception {
        if (otherProcess()) peer = PeerProcess.start(Server.class);
        else server = new Server();
        int port = peer == null ? server.listener.port() : peer.port();
        group = CountingSocketChannel.newGroup("purchase-client");
        for (int i = 0; i < CLIENTS; i++) {
            Client client = clients[i] = new Client();
            Bootstrap bootstrap = new Bootstrap().group(group).channel(CountingSocketChannel.class).handler(pipeline(client));
            client.network = NetworkClient.connect(bootstrap, new InetSocketAddress("127.0.0.1", port));
            client.connection = client.open.poll(10, TimeUnit.SECONDS);
            if (client.connection == null) throw new AssertionError("No purchase connection");
        }
    }

    @Benchmark public void purchase(ThreadParams thread) throws InterruptedException {
        int index = thread.getThreadIndex();
        clients[index].send(index);
    }

    /** One outstanding purchase per connection. Includes both frame codecs and the reply reaching the client. */
    @Benchmark @BenchmarkMode(Mode.SampleTime) @OutputTimeUnit(TimeUnit.MICROSECONDS)
    public void roundTrip(ThreadParams thread) throws InterruptedException {
        int index = thread.getThreadIndex();
        clients[index].send(index);
        clients[index].drain();
    }

    @TearDown(Level.Iteration) public void verify() throws InterruptedException {
        for (Client client : clients) client.drain();
    }

    @TearDown public void stop() {
        for (Client client : clients) client.network.close();
        group.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
        if (peer != null) peer.close();
        else server.close();
    }

    private static ConnectionInitializer pipeline(ConnectionHandler handler) {
        return ConnectionInitializer.tcp().addLast(NetworkHandlers.lengthFieldFraming(64)).handler(handler).build();
    }

    private static void sendFrame(Connection connection, int first, int second, int third) {
        ByteBuf frame = ByteBufAllocator.DEFAULT.ioBuffer(12, 12).writeInt(first).writeInt(second).writeInt(third);
        if (connection.write(frame) != WriteStatus.ACCEPTED) {
            frame.release();
            throw new IllegalStateException("Purchase frame refused");
        }
    }

    private abstract static class FrameHandler implements ConnectionHandler {
        @Override public void onActive(Connection connection) {}
        @Override public void onInActive(Connection connection) {}
        @Override public void onException(Connection connection, Throwable cause) { connection.close(); }
    }

    private static final class Client extends FrameHandler {
        final ArrayBlockingQueue<Connection> open = new ArrayBlockingQueue<>(1);
        final Semaphore window = new Semaphore(WINDOW);
        final int[] received = new int[PER_CLIENT];
        NetworkClient network;
        Connection connection;
        int sequence;
        boolean invalid;

        @Override public void onActive(Connection connection) { open.add(connection); }

        void send(int index) throws InterruptedException {
            if (!window.tryAcquire(10, TimeUnit.SECONDS)) throw new AssertionError("No purchase replies");
            int id = sequence++;
            sendFrame(connection, id, index * PER_CLIENT + id % PER_CLIENT + 1, id / PER_CLIENT % 16);
        }

        @Override public void onRead(Connection connection, Object message) {
            ByteBuf reply = (ByteBuf) message;
            int id = reply.readInt(), code = reply.readInt(), quantity = reply.readInt();
            int visit = id / PER_CLIENT;
            if (code != SUCCESS || received[id % PER_CLIENT]++ != visit || quantity != visit / 16 + 1) invalid = true;
            window.release();
        }

        void drain() throws InterruptedException {
            if (!window.tryAcquire(WINDOW, 10, TimeUnit.SECONDS)) throw new AssertionError("Missing purchase reply");
            if (invalid) throw new AssertionError("Wrong purchase result or reply order");
            window.release(WINDOW);
        }
    }

    /** Runs here or in the child JVM managed by PeerProcess. */
    public static final class Server extends FrameHandler implements AutoCloseable {
        private final GameRuntime runtime = GameRuntime.builder()
                .domain(PLAYER, RouteExecutors.striped(4)).businessIdDomains(List.of(PLAYER)).build();
        private final Dispatcher dispatcher = Dispatcher.builder(runtime).register(List.of(new StripedPurchaseBenchmark.Shop())).build();
        private final NetworkServer listener = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0), pipeline(this));

        @Override public void onRead(Connection connection, Object message) {
            ByteBuf request = (ByteBuf) message;
            int id = request.readInt(), player = request.readInt(), item = request.readInt();
            dispatcher.dispatch(GameContext.of(PLAYER, player, ROLE, player), new Buy(item),
                    answer -> sendFrame(connection, id, answer.code(), answer.code() == SUCCESS ? (int) answer.data() : 0));
        }

        @Override public void close() {
            listener.close();
            runtime.close();
        }

        public static void main(String[] args) throws Exception {
            Server server = new Server();
            PeerProcess.serve(server, server.listener.port());
        }
    }
}
