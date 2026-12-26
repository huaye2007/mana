package cn.managame.runtime.dispatch;

import static cn.managame.FrameworkErrorCodes.INVALID_ROUTE_KEY;
import static cn.managame.FrameworkErrorCodes.SUCCESS;
import static org.junit.jupiter.api.Assertions.assertEquals;

import cn.managame.network.connection.Connection;
import cn.managame.network.connection.ConnectionHandler;
import cn.managame.network.netty.ConnectionInitializer;
import cn.managame.network.netty.NetworkHandlers;
import cn.managame.network.netty.NetworkServer;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameTask;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.annotation.HandleMethod;
import cn.managame.runtime.executor.RouteExecutors;
import io.netty.handler.codec.string.StringDecoder;
import io.netty.handler.codec.string.StringEncoder;
import io.netty.util.AttributeKey;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * How an application receives player requests: its own packet format, its own session per connection, and the
 * framework's Dispatcher only to run each message on its handler. Here a packet is the text
 * {@code seq|type|payload}, length-prefixed; answers are {@code seq|ok|result} or {@code seq|err|code|args}, the
 * failure's args joined by commas.
 */
class PlayerGatewayExampleTest {
    private static final int PLAYER = 1, LOGIN = 2;
    private static final int MAX_WAITING = 4;
    private static final int SOLD_OUT = 10_001;   // the game's own code; its message shows the item
    private static final byte ROLE = 1;
    private static final AttributeKey<Session> SESSION = AttributeKey.valueOf("example.session");

    // The application's messages
    record Login(long roleId) {}
    record Buy(int item) {}

    /**
     * The application's session, kept on its connection: the connection and, once logged in, the role it acts for. It
     * is no Context: the gateway builds each message's context from it.
     */
    record Session(Connection connection, long roleId) {}

    @Domain(LOGIN)
    static class Accounts {
        @HandleMethod(routeKey = "roleId") HandleResult login(Login login) { return HandleResult.ok("welcome " + login.roleId()); }
    }

    @Domain(PLAYER)
    static class Shop {
        @HandleMethod HandleResult buy(HandleContext context, Buy buy) {
            if (buy.item() > 9) return HandleResult.fail(SOLD_OUT, String.valueOf(buy.item()));
            return HandleResult.ok("role " + context.businessId() + " bought " + buy.item());
        }
    }

    /**
     * The application's ConnectionHandler: it decodes packets, keeps the session, gives each message the context of
     * the role it acts for, and writes answers through its callback, which holds the connection and the packet's seq.
     */
    record Gateway(Dispatcher dispatcher, GameTask<GameContext> logout) implements ConnectionHandler {
        @Override public void onActive(Connection connection) { connection.set(SESSION, new Session(connection, 0)); }

        @Override public void onRead(Connection connection, Object message) {
            String[] packet = ((String) message).split("\\|", 3);
            String seq = packet[0];
            Object body = switch (packet[1]) {
                case "login" -> new Login(Long.parseLong(packet[2]));
                case "buy" -> new Buy(Integer.parseInt(packet[2]));
                default -> throw new IllegalArgumentException("Unknown packet type " + packet[1]);
            };
            Session session = connection.get(SESSION);
            if (body instanceof Buy && session.roleId() == 0) {
                connection.write(seq + "|err|" + INVALID_ROUTE_KEY + "|");
                return;
            }
            dispatcher.dispatch(context(session), body, result -> {
                if (result.code() != SUCCESS) {
                    connection.write(seq + "|err|" + result.code() + "|" + String.join(",", result.args()));
                    return;
                }
                // a login answered: bind the role before the client hears of it, so its next packets act for it
                if (body instanceof Login login) connection.set(SESSION, new Session(connection, login.roleId()));
                connection.write(seq + "|ok|" + result.data());
            });
        }

        @Override public void onInActive(Connection connection) {
            Session session = connection.get(SESSION);
            if (session.roleId() != 0) dispatcher.runtime().handOn(context(session), logout);
        }

        /** Whom a message from the session acts for: the role, on its own route, or nobody before login. */
        private static GameContext context(Session session) {
            long role = session.roleId();
            return role == 0 ? GameContext.of(LOGIN, 0) : GameContext.of(PLAYER, role, ROLE, role);
        }

        @Override public void onException(Connection connection, Throwable cause) { connection.close(); }
    }

    private final GameRuntime runtime = GameRuntime.builder()
            .domain(PLAYER, RouteExecutors.virtualThreads(MAX_WAITING, Duration.ofMinutes(1)))
            .domain(LOGIN, RouteExecutors.striped(2)).businessIdDomains(List.of(PLAYER)).build();
    private final BlockingQueue<Long> loggedOut = new LinkedBlockingQueue<>();
    private final NetworkServer server = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
            ConnectionInitializer.tcp()
                    .addLast(NetworkHandlers.lengthFieldFraming(1024))
                    .addLast("string-decoder", new StringDecoder(StandardCharsets.UTF_8))
                    .addLast("string-encoder", new StringEncoder(StandardCharsets.UTF_8))
                    .handler(new Gateway(Dispatcher.builder(runtime).register(List.of(new Accounts(), new Shop())).build(),
                            context -> loggedOut.add(context.businessId())))
                    .build());

    @AfterEach void stop() {
        server.close();
        runtime.close();
    }

    @Test void requestsActForTheRoleTheSessionLoggedIn() throws Exception {
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            DataInputStream in = new DataInputStream(socket.getInputStream());

            send(out, "1|buy|5");
            assertEquals("1|err|" + INVALID_ROUTE_KEY + "|", receive(in), "nobody to act for yet");
            send(out, "2|login|1001");
            assertEquals("2|ok|welcome 1001", receive(in));
            for (int item = 3; item <= 5; item++) send(out, item + "|buy|" + item);
            for (int item = 3; item <= 5; item++) assertEquals(item + "|ok|role 1001 bought " + item, receive(in));
            send(out, "6|buy|12");
            assertEquals("6|err|" + SOLD_OUT + "|12", receive(in), "the item travels with the code");
        }
        assertEquals(1001L, loggedOut.poll(5, TimeUnit.SECONDS));
    }

    @Test void disconnectStillReachesAFullPlayerRoute() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        try {
            try (Socket socket = new Socket("127.0.0.1", server.port())) {
                socket.setSoTimeout(5000);
                send(new DataOutputStream(socket.getOutputStream()), "1|login|1001");
                assertEquals("1|ok|welcome 1001", receive(new DataInputStream(socket.getInputStream())));
                GameContext player = GameContext.of(PLAYER, 1001, ROLE, 1001);
                runtime.execute(player, context -> release.await());
                for (int i = 0; i < MAX_WAITING; i++) runtime.execute(player, context -> {});
            }
            server.close(); // Wait for onInActive while the player's queue is still full.
        } finally {
            release.countDown();
        }
        assertEquals(1001L, loggedOut.poll(5, TimeUnit.SECONDS));
    }

    private static void send(DataOutputStream out, String packet) throws Exception {
        byte[] bytes = packet.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
        out.flush();
    }

    private static String receive(DataInputStream in) throws Exception {
        byte[] bytes = new byte[in.readInt()];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
