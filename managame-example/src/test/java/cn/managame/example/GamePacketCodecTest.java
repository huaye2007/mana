package cn.managame.example;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.network.connection.Connection;
import cn.managame.network.connection.ConnectionHandler;
import cn.managame.network.connection.WriteStatus;
import cn.managame.network.netty.ConnectionInitializer;
import cn.managame.network.netty.NettyConnection;
import cn.managame.network.netty.NetworkHandlers;
import cn.managame.network.netty.NetworkServer;
import com.google.protobuf.StringValue;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelOption;
import io.netty.channel.WriteBufferWaterMark;
import java.io.DataInputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class GamePacketCodecTest {
    @Test void queuedPacketsCountAgainstTheWaterMarkBeforeEncoding() throws Exception {
        Protocols protocols = Protocols.of(Map.of(1, StringValue.getDefaultInstance()));
        GamePacket packet = protocols.packet(1, StringValue.of("x".repeat(8192)));
        var sizes = GamePacketCodec.SIZES.newHandle();
        assertEquals(16, sizes.size(new GamePacket()));
        assertEquals(0, sizes.size(Unpooled.EMPTY_BUFFER));
        var connected = new ArrayBlockingQueue<NettyConnection>(1);
        ConnectionInitializer gateway = ConnectionInitializer.tcp()
                .addLast(NetworkHandlers.lengthFieldFraming(GamePacketCodec.MAX_FRAME_LENGTH))
                .addLast("game-codec", new GamePacketCodec(protocols))
                .handler(new ConnectionHandler() {
                    @Override public void onActive(Connection c) { connected.add((NettyConnection) c); }
                    @Override public void onRead(Connection c, Object message) {}
                    @Override public void onInActive(Connection c) {}
                    @Override public void onException(Connection c, Throwable cause) { c.close(); }
                }).build();
        ServerBootstrap bootstrap = new ServerBootstrap().childHandler(gateway)
                .childOption(ChannelOption.MESSAGE_SIZE_ESTIMATOR, GamePacketCodec.SIZES)
                .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(4096, 8192));
        try (NetworkServer server = NetworkServer.start(bootstrap, new InetSocketAddress("127.0.0.1", 0));
             Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            NettyConnection c = connected.poll(5, TimeUnit.SECONDS);
            assertNotNull(c);
            CountDownLatch ready = new CountDownLatch(1), release = new CountDownLatch(1);
            c.channel().eventLoop().execute(() -> {
                ready.countDown();
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            try {
                assertTrue(ready.await(5, TimeUnit.SECONDS));
                assertEquals(WriteStatus.ACCEPTED, c.write(packet));
                assertEquals(WriteStatus.NOT_WRITABLE, c.write(packet));
            } finally {
                release.countDown();
            }
            DataInputStream in = new DataInputStream(socket.getInputStream());
            int length = in.readInt();
            assertEquals(sizes.size(packet), Integer.BYTES + length);
            assertEquals(length, in.readNBytes(length).length);
        }
    }
}
