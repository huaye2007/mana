package cn.managame.network.netty;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.network.connection.Connection;
import cn.managame.network.netty.TestSupport.RecordingHandler;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import io.netty.util.AttributeKey;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class NetworkClientTest {
    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) { return socket.getLocalPort(); }
    }

    private static void eventually(BooleanSupplier condition, String message) throws InterruptedException {
        for (int i = 0; i < 250 && !condition.getAsBoolean(); i++) TimeUnit.MILLISECONDS.sleep(20);
        assertTrue(condition.getAsBoolean(), message);
    }

    @Test void reconnectsUntilTheServerIsUpAndAfterTheConnectionDrops() throws Exception {
        InetSocketAddress address = new InetSocketAddress("127.0.0.1", freePort());
        RecordingHandler client = new RecordingHandler(), server = new RecordingHandler();
        NetworkClient connector = NetworkClient.connect(new Bootstrap().handler(ConnectionInitializer.tcp().handler(client).build()),
                address, Duration.ofMillis(20), Duration.ofMillis(100));
        try {
            TimeUnit.MILLISECONDS.sleep(150);
            assertFalse(connector.isConnected(), "nothing listens yet; the client keeps trying");

            try (NetworkServer listener = NetworkServer.start(address, ConnectionInitializer.tcp().handler(server).build())) {
                assertEquals("active", client.next(), "connected once the server is up");
                eventually(connector::isConnected, "reported as connected");

                assertEquals("active", server.next());
                server.connections.take().close();
                assertEquals("inactive", client.next());
                assertEquals("active", client.next(), "reconnected after the server dropped the connection");

                connector.close();
                assertEquals("inactive", client.next());
                assertNull(client.poll(300), "a closed client does not reconnect");
                assertFalse(connector.isConnected());
            }
        } finally {
            connector.close();
        }
    }

    @Test void retryJitterRespectsBothBoundsEvenAtTheCap() {
        assertEquals(100, NetworkClient.retryDelay(100, 100, 100));
        for (long base : List.of(100L, 200L, 1000L)) {
            Set<Long> delays = new HashSet<>();
            for (int i = 0; i < 100; i++) {
                long delay = NetworkClient.retryDelay(base, 100, 1000);
                assertTrue(delay >= Math.max(100, base - base / 5));
                assertTrue(delay <= Math.min(1000, base + base / 5));
                delays.add(delay);
            }
            assertTrue(delays.size() > 1);
        }
    }

    @Test void aConnectionClosedAtOnceWaitsLongerEachTime() throws Exception {
        AtomicInteger accepted = new AtomicInteger();
        RecordingHandler refusing = new RecordingHandler() {   // as a server refusing a handshake does
            @Override public void onActive(Connection connection) {
                accepted.incrementAndGet();
                connection.close();
            }
        };
        try (NetworkServer server = NetworkServer.start(TestSupport.LOCAL, ConnectionInitializer.tcp().handler(refusing).build());
             NetworkClient client = NetworkClient.connect(new Bootstrap().handler(ConnectionInitializer.tcp().handler(new RecordingHandler()).build()),
                     server.localAddress(), Duration.ofMillis(10), Duration.ofSeconds(10))) {
            TimeUnit.MILLISECONDS.sleep(1000);
        }
        assertTrue(accepted.get() >= 2 && accepted.get() <= 10, "10, 20, 40 ms and so on come to 7 in a second; saw " + accepted);
    }

    @Test void aConnectionThatStayedUpStartsOverFromTheShortestWait() throws Exception {
        AtomicInteger accepted = new AtomicInteger();
        RecordingHandler server = new RecordingHandler() {
            @Override public void onActive(Connection connection) {
                if (accepted.incrementAndGet() <= 5) connection.close();   // the waits grow to the longest
                else super.onActive(connection);
            }
        };
        try (NetworkServer listener = NetworkServer.start(TestSupport.LOCAL, ConnectionInitializer.tcp().handler(server).build());
             NetworkClient client = NetworkClient.connect(new Bootstrap().handler(ConnectionInitializer.tcp().handler(new RecordingHandler()).build()),
                     listener.localAddress(), Duration.ofMillis(20), Duration.ofMillis(400))) {
            Connection steady = server.connections.poll(5, TimeUnit.SECONDS);
            assertNotNull(steady);
            TimeUnit.MILLISECONDS.sleep(450);
            long closed = System.nanoTime();
            steady.close();
            assertNotNull(server.connections.poll(5, TimeUnit.SECONDS), "connected again");
            long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - closed);
            assertTrue(waited < 200, "20 ms rather than 400; waited " + waited);
        }
    }

    @Test void aMissingHandlerIsRejectedBeforeSchedulingTheDial() {
        assertThrows(IllegalArgumentException.class, () -> NetworkClient.connect(new Bootstrap(), TestSupport.LOCAL));
    }

    @Test void sharedClientsUseAllTheWorkers() throws Exception {
        EventLoopGroup group = NetworkTransports.newEventLoopGroup(4, "shared");
        List<NetworkClient> clients = new ArrayList<>();
        RecordingHandler handler = new RecordingHandler();
        Bootstrap bootstrap = new Bootstrap().group(group).handler(ConnectionInitializer.tcp().handler(handler).build());
        AttributeKey<Integer> slot = AttributeKey.valueOf(NetworkClientTest.class, "slot");
        try (NetworkServer server = NetworkServer.start(TestSupport.LOCAL, ConnectionInitializer.tcp().handler(new RecordingHandler()).build())) {
            for (int i = 0; i < 4; i++) clients.add(NetworkClient.connect(bootstrap.attr(slot, i), server.localAddress()));
            assertNull(bootstrap.config().channelFactory());
            assertTrue(bootstrap.config().options().isEmpty());
            Set<EventLoop> workers = new HashSet<>();
            Set<Integer> slots = new HashSet<>();
            for (int i = 0; i < 4; i++) {
                assertEquals("active", handler.next());
                NettyConnection connection = (NettyConnection) handler.connections.remove();
                workers.add(connection.channel().eventLoop());
                slots.add(connection.get(slot));
            }
            assertEquals(4, workers.size());
            assertEquals(Set.of(0, 1, 2, 3), slots);
        } finally {
            clients.forEach(NetworkClient::close);
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    @Test void closingBeforeRegistrationCancelsTheDialOnASharedLoop() throws Exception {
        EventLoopGroup group = NetworkTransports.newEventLoopGroup(1, "shared");
        CountDownLatch release = new CountDownLatch(1);
        RecordingHandler server = new RecordingHandler();
        try (NetworkServer listener = NetworkServer.start(TestSupport.LOCAL, ConnectionInitializer.tcp().handler(server).build())) {
            group.execute(() -> {
                try { release.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            });
            Bootstrap bootstrap = new Bootstrap().group(group).handler(ConnectionInitializer.tcp().handler(new RecordingHandler()).build());
            NetworkClient client = NetworkClient.connect(bootstrap, listener.localAddress());
            client.close();
            release.countDown();
            group.submit(() -> {}).sync();
            assertNull(server.poll(300));
            assertFalse(group.isShuttingDown());
        } finally {
            release.countDown();
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    @Test void refusedCloseDoesNotStopReconnecting() throws Exception {
        checkRefusedClose(new Bootstrap());
    }

    @Test void refusedCloseOnASharedLoopDoesNotStopReconnecting() throws Exception {
        EventLoopGroup group = NetworkTransports.newEventLoopGroup(1, "shared");
        try {
            checkRefusedClose(new Bootstrap().group(group));
            assertFalse(group.isShuttingDown());
        } finally {
            group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    private static void checkRefusedClose(Bootstrap bootstrap) throws Exception {
        RecordingHandler handler = new RecordingHandler();
        bootstrap.handler(ConnectionInitializer.tcp().handler(handler).build());
        try (NetworkServer server = NetworkServer.start(TestSupport.LOCAL, ConnectionInitializer.tcp().handler(new RecordingHandler()).build());
             NetworkClient client = NetworkClient.connect(bootstrap, server.localAddress())) {
            assertEquals("active", handler.next());
            NettyConnection connection = (NettyConnection) handler.connections.remove();
            connection.channel().eventLoop().submit(() -> assertThrows(IllegalStateException.class, client::close)).sync();
            assertTrue(client.isConnected());
            connection.close();
            assertEquals("inactive", handler.next());
            assertEquals("active", handler.next());
        }
    }

    @Test void closingAClientThatNeverConnectedStopsIt() throws Exception {
        RecordingHandler client = new RecordingHandler();
        NetworkClient connector = NetworkClient.connect(new InetSocketAddress("127.0.0.1", freePort()),
                ConnectionInitializer.tcp().handler(client).build());
        TimeUnit.MILLISECONDS.sleep(100);
        connector.close();
        assertFalse(connector.isConnected());
        assertNull(client.poll(200));
    }
}
