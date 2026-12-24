package cn.managame.benchmark.network;

import cn.managame.benchmark.CountingSocketChannel;
import cn.managame.benchmark.PeerProcess;
import cn.managame.metrics.Metrics;
import cn.managame.network.connection.Connection;
import cn.managame.network.connection.ConnectionHandler;
import cn.managame.network.connection.WriteStatus;
import cn.managame.network.netty.ConnectionInitializer;
import cn.managame.network.netty.NetworkClient;
import cn.managame.network.netty.NetworkHandlers;
import cn.managame.network.netty.NetworkServer;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

/**
 * A server that echoes every length-framed message and clients holding {@code connections} connections to it over
 * loopback, on network's default pipeline, which consolidates flushes; the server runs in this process or, with {@code otherProcess},
 * in an {@link EchoPeer} of its own. Each echo runs {@code onEcho}. Frames are duplicates of one payload, so the
 * benchmarks measure the transport, not the making of messages. The clients' channels count the bytes on the wire.
 */
final class EchoFixture implements AutoCloseable {
    private static final int MAX_FRAME = 8 * 1024 * 1024;
    /** What rpc sets, so that both see the same back pressure; Netty's own 64 KiB refuses a window of 1024 at once. */
    private static final WriteBufferWaterMark WATER_MARK = new WriteBufferWaterMark(1 << 20, 4 << 20);
    private final NetworkServer server;
    private final PeerProcess peer;
    private final EventLoopGroup clientGroup;
    private final List<NetworkClient> clients = new ArrayList<>();
    final List<Connection> open = new CopyOnWriteArrayList<>();
    final ByteBuf payload;

    EchoFixture(int payloadSize, int connections, boolean otherProcess, Runnable onEcho) throws IOException, InterruptedException {
        this(payloadSize, connections, otherProcess, Metrics.noop(), onEcho);
    }

    EchoFixture(int payloadSize, int connections, boolean otherProcess, Metrics metrics, Runnable onEcho) throws IOException, InterruptedException {
        payload = Unpooled.directBuffer(payloadSize).writeZero(payloadSize);
        server = otherProcess ? null : startServer(metrics);
        peer = otherProcess ? PeerProcess.start(EchoPeer.class) : null;
        int port = otherProcess ? peer.port() : server.port();
        clientGroup = CountingSocketChannel.newGroup("echo-client");
        Bootstrap bootstrap = new Bootstrap().group(clientGroup).channel(CountingSocketChannel.class)
                .option(ChannelOption.WRITE_BUFFER_WATER_MARK, WATER_MARK)
                .handler(pipeline(Metrics.noop(), new Handler() {
                    @Override public void onActive(Connection connection) { open.add(connection); }

                    @Override public void onRead(Connection connection, Object message) { onEcho.run(); }
                }));
        for (int i = 0; i < connections; i++)
            clients.add(NetworkClient.connect(bootstrap, new InetSocketAddress("127.0.0.1", port)));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (open.size() < connections) {
            if (System.nanoTime() > deadline) throw new IllegalStateException("The connections did not open");
            Thread.sleep(10);
        }
    }

    /** The echo server, on a free loopback port. */
    static NetworkServer startServer() { return startServer(Metrics.noop()); }

    private static NetworkServer startServer(Metrics metrics) {
        return startServer(ConnectionInitializer.tcp().addLast(NetworkHandlers.lengthFieldFraming(MAX_FRAME)), metrics);
    }

    static NetworkServer startServer(ConnectionInitializer.Builder transport, Metrics metrics) {
        return NetworkServer.start(new ServerBootstrap().childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, WATER_MARK)
                .childHandler(transport.handler(new Handler() {
                    @Override public void onRead(Connection connection, Object message) {
                        ByteBuf frame = ((ByteBuf) message).retain();
                        if (connection.write(frame) != WriteStatus.ACCEPTED) frame.release();
                    }
                }).metrics(metrics, "echo").build()), new InetSocketAddress("127.0.0.1", 0));
    }

    private static ConnectionInitializer pipeline(Metrics metrics, ConnectionHandler handler) {
        return ConnectionInitializer.tcp()
                .addLast(NetworkHandlers.lengthFieldFraming(MAX_FRAME))
                .handler(handler)
                .metrics(metrics, "echo")
                .build();
    }

    /** Sends a duplicate of the payload on the {@code index}-th connection, modulo their number. */
    boolean send(int index) {
        ByteBuf frame = payload.retainedDuplicate();
        if (open.get(index % open.size()).write(frame) == WriteStatus.ACCEPTED) return true;
        frame.release();
        return false;
    }

    @Override public void close() {
        clients.forEach(NetworkClient::close);
        clientGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
        if (server != null) server.close();
        if (peer != null) peer.close();
        payload.release();
    }

    private abstract static class Handler implements ConnectionHandler {
        @Override public void onActive(Connection connection) {}

        @Override public void onInActive(Connection connection) {}

        @Override public void onException(Connection connection, Throwable cause) { connection.close(); }
    }
}
