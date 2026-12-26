package cn.managame.rpc;

import static cn.managame.FrameworkErrorCodes.HANDLER_NOT_FOUND;
import static cn.managame.FrameworkErrorCodes.RPC_HANDLER_ERROR;
import static cn.managame.FrameworkErrorCodes.RPC_OVERLOADED;
import static cn.managame.FrameworkErrorCodes.RPC_PROTOCOL_ERROR;
import static cn.managame.FrameworkErrorCodes.RPC_TIMEOUT;
import static cn.managame.FrameworkErrorCodes.RPC_UNAVAILABLE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import cn.managame.FrameworkErrorCodes;
import cn.managame.Metadata;
import cn.managame.MetadataKey;
import cn.managame.metrics.Counter;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import cn.managame.network.connection.Connection;
import cn.managame.network.connection.WriteStatus;
import cn.managame.network.netty.NettyConnection;
import cn.managame.network.netty.PipelineNames;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.IoEventLoop;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.WriteBufferWaterMark;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.util.ResourceLeakDetector;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Node 1, a world server, listens; node 2, a game server that does not listen, dials it. */
class RpcNodeTest {
    private static final InetSocketAddress LOOPBACK = new InetSocketAddress("127.0.0.1", 0);
    private static final MetadataKey<String> TRACE = MetadataKey.stringKey(1);
    private static final MetadataKey<Integer> SERVICE = MetadataKey.intKey(2);
    private static final MetadataKey<String> TOKEN = MetadataKey.stringKey(3);
    private static final int ECHO = 1, FIELDS = 2, LATER = 3, KEEP = 4, BOOM = 5, SILENT = 6, TWICE = 7, BIG = 8,
            HOLD = 9, CLOSE = 10, DROP = 11, REFUSE = 12, NOTE = 20, ORDER = 21;
    private static final int SOLD_OUT = 10_001;   // the game's own code

    /** What handlers were sent, which peers they heard come and go, and what callbacks got. */
    private final BlockingQueue<String> seen = new LinkedBlockingQueue<>(), events = new LinkedBlockingQueue<>(),
            answers = new LinkedBlockingQueue<>();
    /** Requests a HOLD handler keeps, to be answered by the test. */
    private final BlockingQueue<Held> held = new LinkedBlockingQueue<>();
    private final Map<Long, List<Integer>> orders = new ConcurrentHashMap<>();
    private final List<RpcNode> nodes = new ArrayList<>();
    private final List<AutoCloseable> closeables = new ArrayList<>();
    private Duration timeout = RpcNode.DEFAULT_TIMEOUT, heartbeat = Duration.ofSeconds(5);
    private RpcNode world, game;

    record Held(Connection connection, int requestId, String text) {}

    @BeforeAll static void detectLeaks() { ResourceLeakDetector.setLevel(ResourceLeakDetector.Level.PARANOID); }

    @AfterEach void closeNodes() throws Exception {
        nodes.forEach(RpcNode::close);
        for (AutoCloseable closeable : closeables) closeable.close();
    }

    /**
     * A handler as an application writes one: it decides by the message and its command what to do, and tells a
     * restart of a peer by the incarnation it saw last.
     */
    private class Handler implements RpcHandler {
        private final String name;
        private final Map<Integer, Long> incarnations = new ConcurrentHashMap<>();

        Handler(String name) { this.name = name; }

        @Override public void handleMessage(RpcPeer rpcPeer, Connection connection, Object msg) {
            switch (msg) {
                case RpcRequest request -> answer(name, rpcPeer, connection, request);
                case RpcNotify notify when notify.command() == ORDER ->
                        orders.computeIfAbsent(notify.routeKey(), key -> new CopyOnWriteArrayList<>()).add(notify.body().getInt(notify.body().readerIndex()));
                case RpcNotify notify -> seen.add(name + " notified " + text(notify.body()) + " from " + rpcPeer.nodeId());
                default -> fail("Unexpected " + msg);
            }
        }

        @Override public void onConnected(RpcPeer rpcPeer) {
            Long last = incarnations.put(rpcPeer.nodeId(), rpcPeer.incarnation());
            boolean restarted = last != null && last != rpcPeer.incarnation();
            events.add(name + " connected " + rpcPeer.nodeId() + (restarted ? " restarted" : "") + " with " + rpcPeer.connectionCount());
        }

        @Override public void onDisconnected(RpcPeer rpcPeer) { events.add(name + " disconnected " + rpcPeer.nodeId()); }
    }

    private void answer(String name, RpcPeer rpcPeer, Connection connection, RpcRequest request) {
        int id = request.requestId();
        String text = text(request.body()); // decoded here: the request is released when the handler returns
        switch (request.command()) {
            case ECHO -> rpcPeer.reply(connection, RpcResponse.of(id, request.metadata(), text(name + " got " + text + " from " + rpcPeer.nodeId())));
            case FIELDS -> rpcPeer.reply(connection, RpcResponse.of(id, text(request.routeKey() + " " + request.businessType() + " " + request.businessId()
                    + " " + request.metadata().get(TRACE) + " " + (id != 0) + " " + (request.deadline() != 0))));
            case LATER -> Thread.ofVirtual().start(() -> {
                sleep(200);
                rpcPeer.reply(connection, RpcResponse.of(id, text(name + " later " + text)));
            });
            case KEEP -> { // keeps the request past the handler: retains it, and releases it when done
                request.retain();
                Thread.ofVirtual().start(() -> {
                    try {
                        rpcPeer.reply(connection, RpcResponse.of(id, text(name + " kept " + text(request.body()))));
                    } finally {
                        request.release();
                    }
                });
            }
            case BOOM -> throw new IllegalStateException("boom");
            case SILENT -> {}
            case TWICE -> {
                rpcPeer.reply(connection, RpcResponse.of(id, text("first")));
                rpcPeer.reply(connection, RpcResponse.of(id, text("second")));
            }
            case BIG -> rpcPeer.reply(connection, RpcResponse.of(id, text("y".repeat(2000))));
            case HOLD -> held.add(new Held(connection, id, text));
            case CLOSE -> {
                rpcPeer.reply(connection, RpcResponse.of(id, text(name + " closing")));
                connection.close();
            }
            case REFUSE -> rpcPeer.reply(connection, RpcResponse.failure(id, SOLD_OUT, Metadata.builder().put(TRACE, "t-1").build(), text("3 of 5")));
            case DROP -> { // the connection drops before the answer is ready, which then goes on another connection
                connection.close();
                Thread.ofVirtual().start(() -> {
                    await(() -> !connection.isActive());
                    sleep(100);
                    seen.add(name + " answered after the drop: " + rpcPeer.reply(connection, RpcResponse.of(id, text(name + " still got " + text))));
                });
            }
            default -> rpcPeer.reply(connection, RpcResponse.failure(id, 999));
        }
    }

    /** Records "ok <body>" or "fail <code>", and "on the caller" when it ran on the thread that made the call. */
    private RpcCallback recorder() {
        Thread caller = Thread.currentThread();
        return (request, response) -> answers.add((Thread.currentThread() == caller ? "on the caller " : "")
                + (response.isSuccess() ? "ok " + text(response.body()) : "fail " + response.code()));
    }

    private RpcNode.Builder node(int id, String name) {
        return RpcNode.builder().nodeId(id).handler(new Handler(name)).timeout(timeout).heartbeatInterval(heartbeat);
    }

    private RpcNode start(RpcNode.Builder builder) {
        RpcNode node = builder.start();
        nodes.add(node);
        return node;
    }

    private static InetSocketAddress at(RpcNode node) { return new InetSocketAddress("127.0.0.1", node.port()); }

    /** World listens, game dials it with {@code connections} connections; both see each other connected. */
    private RpcPeer connect(int connections) {
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").redialDelay(Duration.ofSeconds(10), Duration.ofSeconds(10)));
        RpcPeer peer = game.createPeer(1, at(world), connections);
        await(() -> peer.connectionCount() == connections && world.peer(2) != null && world.peer(2).connectionCount() == connections);
        return peer;
    }

    /** Application example: only calls expecting large replies share these permits. */
    @Test void limitOnlyCallsWithLargeReplies() throws Exception {
        RpcPeer peer = connect(1);
        Semaphore permits = new Semaphore(1);
        RpcCallback callback = recorder();
        for (int i = 0; i < 2; i++) {
            if (!permits.tryAcquire()) continue;
            try {
                peer.call(RpcRequest.of(HOLD, text("large")), (request, response) -> {
                    try { callback.onResponse(request, response); }
                    finally { permits.release(); }
                });
            } catch (RuntimeException | Error e) {
                permits.release();
                throw e;
            }
        }
        Held large = next(held);
        assertEquals(1, peer.pendingCount());
        peer.call(RpcRequest.of(ECHO, text("small")), callback);
        assertEquals("ok world got small from 2", next(answers));
        world.peer(2).reply(large.connection(), RpcResponse.of(large.requestId(), text("done")));
        assertEquals("ok done", next(answers));
        await(() -> permits.availablePermits() == 1);
    }

    @Test void aCallIsAnsweredAndItsCallbackGetsTheRequestBack() throws Exception {
        RpcPeer peer = connect(1);
        Metadata trace = Metadata.builder().put(TRACE, "t-1").build();
        peer.call(RpcRequest.of(ECHO, 7, (byte) 3, 42, trace, text("hi")), recorder());
        assertEquals("ok world got hi from 2", next(answers));
        peer.call(RpcRequest.of(FIELDS, 7, (byte) 3, 42, trace, text("")), recorder());
        assertEquals("ok 7 3 42 t-1 true true", next(answers), "every field reached the callee, with an id and a deadline");

        BlockingQueue<String> back = new LinkedBlockingQueue<>();
        peer.call(RpcRequest.of(ECHO, 9, (byte) 5, 77, trace, text("x")), (request, response) -> back.add(request.command() + " "
                + request.routeKey() + " " + request.businessType() + " " + request.businessId() + " " + request.metadata().get(TRACE)
                + " " + (request.requestId() != 0) + " " + (request.deadline() != 0) + " " + request.body().readableBytes()
                + " " + response.metadata().get(TRACE)));
        assertEquals(ECHO + " 9 5 77 t-1 true true 0 t-1", next(back), "the request as sent, without its body, and the answer's metadata");
    }

    @Test void answersMayComeLaterFromAnotherThread() throws Exception {
        RpcPeer peer = connect(1);
        peer.call(RpcRequest.of(LATER, text("a")), recorder());
        peer.call(RpcRequest.of(KEEP, text("b")), recorder());
        assertEquals(List.of("ok world kept b", "ok world later a"), List.of(next(answers), next(answers)));
    }

    @Test void theDialedNodeCallsAndNotifiesTheNodeThatDialedIt() throws Exception {
        connect(1);
        RpcPeer gamePeer = world.peer(2);
        assertFalse(gamePeer.isOutbound());
        gamePeer.call(RpcRequest.of(ECHO, text("hello")), recorder());
        assertEquals("ok game got hello from 1", next(answers));
        assertEquals(WriteStatus.ACCEPTED, gamePeer.notify(RpcNotify.of(NOTE, text("mail"))));
        assertEquals("game notified mail from 1", next(seen));
        assertEquals(WriteStatus.ACCEPTED, game.peer(1).notify(RpcNotify.of(NOTE, text("up"))));
        assertEquals("world notified up from 2", next(seen));
    }

    @Test void aBroadcastSharesOneBody() throws Exception {
        world = start(node(1, "world").listen(LOOPBACK));
        RpcNode first = start(node(2, "first")), second = start(node(3, "second"));
        first.createPeer(1, at(world));
        second.createPeer(1, at(world));
        await(() -> world.peers().size() == 2 && world.peers().stream().allMatch(RpcPeer::isConnected));
        ByteBuf body = text("news");
        assertEquals(2, world.broadcast(world.peers(), RpcNotify.of(NOTE, body)));
        assertEquals(List.of("first notified news from 1", "second notified news from 1"), sorted(next(seen), next(seen)));
        await(() -> body.refCnt() == 0);
    }

    @Test void aMissingBroadcastTargetDoesNotRetainTheBody() throws Exception {
        RpcPeer peer = connect(1);
        ByteBuf body = text("news");
        assertThrows(NullPointerException.class,
                () -> game.broadcast(Arrays.asList(peer, game.peer(99), peer), RpcNotify.of(NOTE, body)));
        assertEquals("world notified news from 2", next(seen));
        await(() -> body.refCnt() == 0);
        assertTrue(seen.isEmpty());
    }

    @Test void failuresReachTheCallbackAsCodes() throws Exception {
        timeout = Duration.ofMillis(300);
        RpcPeer peer = connect(1);
        peer.call(RpcRequest.of(BOOM, text("")), recorder());
        assertEquals("fail " + RPC_HANDLER_ERROR, next(answers));
        peer.call(RpcRequest.of(SILENT, text("")), recorder());
        assertEquals("fail " + RPC_TIMEOUT, next(answers), "the node's timeout");
        long start = System.nanoTime();
        peer.call(RpcRequest.of(SILENT, text("")), Duration.ofMillis(50), recorder());
        assertEquals("fail " + RPC_TIMEOUT, next(answers));
        assertTrue(System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(250), "the call's own timeout");
        peer.call(RpcRequest.of(TWICE, text("")), recorder());
        assertEquals("ok first", next(answers));
        peer.call(RpcRequest.of(ECHO, text("after")), recorder());
        assertEquals("ok world got after from 2", next(answers), "the second answer was dropped");
        assertEquals(0, peer.pendingCount());

        RpcNode plain = start(RpcNode.builder().nodeId(3).listen(LOOPBACK));
        RpcPeer handlerless = game.createPeer(3, at(plain));
        await(handlerless::isConnected);
        handlerless.call(RpcRequest.of(ECHO, text("")), recorder());
        assertEquals("fail " + HANDLER_NOT_FOUND, next(answers));
    }

    @Test void aCallThatCannotGoOutFailsOffTheCallingThread() throws Exception {
        game = start(node(2, "game"));
        RpcPeer nobody = game.createPeer(1, new InetSocketAddress("127.0.0.1", freePort()));
        ByteBuf body = text("lost");
        nobody.call(RpcRequest.of(ECHO, body), recorder());
        assertEquals("fail " + RPC_UNAVAILABLE, next(answers), "not on the caller");
        assertEquals(0, body.refCnt());
        BlockingQueue<String> threads = new LinkedBlockingQueue<>();
        nobody.call(RpcRequest.of(ECHO, text("")), (request, response) -> threads.add(Thread.currentThread().getName()));
        assertTrue(next(threads).startsWith("rpc-io"), "on one of the node's EventLoops");
        ByteBuf note = text("lost");
        assertEquals(WriteStatus.INACTIVE, nobody.notify(RpcNotify.of(NOTE, note)));
        assertEquals(0, note.refCnt());
    }

    @Test void messagesLargerThanTheLargestFrameFailAloneAndTheConnectionSurvives() throws Exception {
        world = start(node(1, "world").listen(LOOPBACK).maxFrameLength(1000));
        game = start(node(2, "game").maxFrameLength(1000));
        RpcPeer peer = game.createPeer(1, at(world));
        await(() -> peer.isConnected() && world.peer(2) != null && world.peer(2).isConnected());

        ByteBuf huge = text("x".repeat(2000));
        assertThrows(IllegalArgumentException.class, () -> peer.call(RpcRequest.of(ECHO, huge), recorder()));
        assertEquals(0, huge.refCnt());
        ByteBuf hugeNote = text("x".repeat(2000));
        assertThrows(IllegalArgumentException.class, () -> peer.notify(RpcNotify.of(NOTE, hugeNote)));
        assertEquals(0, hugeNote.refCnt());

        world.peer(2).call(RpcRequest.of(BIG, text("")), recorder());
        assertEquals("fail " + RPC_PROTOCOL_ERROR, next(answers), "the game's answer is larger than its largest frame");
        peer.call(RpcRequest.of(ECHO, text("small")), recorder());
        assertEquals("ok world got small from 2", next(answers));
        assertEquals(1, peer.connectionCount());
    }

    @Test void keysWithFixedLowBitsUseAllConnectionsAndTravelUnchanged() throws Exception {
        Map<Long, Connection> routes = new ConcurrentHashMap<>();
        world = start(node(1, "world").listen(LOOPBACK).handler((peer, connection, msg) -> {
            if (msg instanceof RpcNotify note) routes.put(note.routeKey(), connection);
            else if (msg instanceof RpcRequest request) {
                boolean same = routes.get(request.routeKey()) == connection;
                peer.reply(connection, RpcResponse.of(request.requestId(), text(same ? "same" : "wrong")));
            }
        }));
        game = start(node(2, "game"));
        RpcPeer peer = game.createPeer(1, at(world), 4);
        await(() -> peer.connectionCount() == 4);
        for (int i = 0; i < 128; i++) {
            long key = (1L << 52) | (long) i << 10 | 7;
            assertEquals(WriteStatus.ACCEPTED, peer.notify(RpcNotify.of(NOTE, key, Unpooled.EMPTY_BUFFER)));
            peer.call(RpcRequest.of(ECHO, key, Unpooled.EMPTY_BUFFER), recorder());
        }
        for (int i = 0; i < 128; i++) assertEquals("ok same", next(answers));
        assertEquals(4, routes.values().stream().distinct().count());
        for (int i = 0; i < 128; i++) assertTrue(routes.containsKey((1L << 52) | (long) i << 10 | 7));
    }

    @Test void messagesWithOneKeyKeepTheirOrderOverSeveralConnections() throws Exception {
        RpcPeer peer = connect(4);
        int perKey = 2000;
        for (int i = 0; i < perKey; i++)
            for (long key = 0; key < 8; key++)
                while (peer.notify(RpcNotify.of(ORDER, key, Unpooled.buffer(4).writeInt(i))) != WriteStatus.ACCEPTED) Thread.onSpinWait();
        await(() -> orders.size() == 8 && orders.values().stream().allMatch(list -> list.size() == perKey));
        for (List<Integer> order : orders.values())
            for (int i = 0; i < perKey; i++) assertEquals(i, order.get(i));
    }

    @Test void aKeyWhoseConnectionIsDownTakesAnotherOne() throws Exception {
        RpcPeer peer = connect(2);
        peer.call(RpcRequest.of(CLOSE, 1, text("")), recorder()); // the world closes slot 1's connection
        assertEquals("ok world closing", next(answers));
        await(() -> peer.connectionCount() == 1);
        assertTrue(events.isEmpty() || !events.contains("game disconnected 1"), "one connection lost: still connected");
        for (long key = 0; key < 4; key++) peer.call(RpcRequest.of(ECHO, key, text("k" + key)), recorder());
        for (int i = 0; i < 4; i++) assertTrue(next(answers).startsWith("ok world got k"));
        assertEquals(WriteStatus.ACCEPTED, peer.notify(RpcNotify.of(NOTE, 1, text("still"))));
        assertEquals("world notified still from 2", next(seen));
    }

    @Test void anAnswerOutlivesTheConnectionItsRequestCameOn() throws Exception {
        RpcPeer peer = connect(2);
        peer.call(RpcRequest.of(DROP, 1, text("q")), Duration.ofSeconds(5), recorder());
        assertEquals("world answered after the drop: ACCEPTED", next(seen));
        assertEquals("ok world still got q", next(answers), "the answer came on the other connection");
        assertEquals(1, peer.connectionCount());
        assertEquals(0, peer.pendingCount());
    }

    @Test void aLateAnswerCannotReachACallAfterRemovingAndRecreatingThePeer() throws Exception {
        RpcPeer first = connect(1);
        RpcPeer inbound = world.peer(2);
        first.call(RpcRequest.of(HOLD, text("first")), Duration.ofSeconds(10), recorder());
        Held old = next(held);
        assertTrue(game.removePeer(1));
        assertEquals("on the caller fail " + RPC_UNAVAILABLE, next(answers));
        await(() -> !inbound.isConnected());

        RpcPeer second = game.createPeer(1, at(world));
        await(() -> second.isConnected() && inbound.isConnected());
        second.call(RpcRequest.of(HOLD, text("second")), Duration.ofSeconds(10), recorder());
        Held current = next(held);
        assertNotEquals(old.requestId(), current.requestId());
        ByteBuf late = text("first");
        assertEquals(WriteStatus.INACTIVE, inbound.reply(old.connection(), RpcResponse.of(old.requestId(), late)));
        assertEquals(0, late.refCnt());
        assertEquals(WriteStatus.ACCEPTED, inbound.reply(current.connection(), RpcResponse.of(current.requestId(), text("second"))));
        assertEquals("ok second", next(answers));
        assertEquals(0, second.pendingCount());
    }

    /** One connection, cut while a request waits: the call fails at once, and the answer written meanwhile is lost. */
    @Test void callsFailAtOnceWhenThePeersLastConnectionCloses() throws Exception {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK).metrics(metrics));
        Proxy proxy = new Proxy(world.port());
        closeables.add(proxy);
        game = start(node(2, "game").redialDelay(Duration.ofMillis(300), Duration.ofMillis(300)));
        RpcPeer peer = game.createPeer(1, new InetSocketAddress("127.0.0.1", proxy.port()));
        await(() -> peer.isConnected() && world.peer(2) != null && world.peer(2).isConnected());
        peer.call(RpcRequest.of(HOLD, text("")), Duration.ofSeconds(10), recorder());
        Held request = next(held);
        long start = System.nanoTime();
        proxy.cut();
        assertEquals("fail " + RPC_UNAVAILABLE, next(answers));
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "long before the call's timeout");
        assertEquals(0, peer.pendingCount());
        await(() -> !world.peer(2).isConnected());
        ByteBuf lost = text("lost");
        assertEquals(WriteStatus.INACTIVE, world.peer(2).reply(request.connection(), RpcResponse.of(request.requestId(), lost)));
        assertEquals(0, lost.refCnt());
        assertEquals(1, metrics.count("managame.rpc.replies.lost", "node", "2"));
    }

    @Test void withNoConnectionUpCallsFailAndTheirCallbacksLeaveTheCaller() throws Exception {
        RpcPeer peer = connect(2);
        world.close();
        await(() -> !peer.isConnected());
        peer.call(RpcRequest.of(ECHO, text("")), recorder());
        assertEquals("fail " + RPC_UNAVAILABLE, next(answers));
        assertEquals(WriteStatus.INACTIVE, peer.notify(RpcNotify.of(NOTE, text(""))));
    }

    @Test void thePeerIsConnectedOnTheFirstConnectionAndDisconnectedOnTheLast() throws Exception {
        RpcPeer peer = connect(3);
        assertEquals(List.of("game connected 1 with 1", "world connected 2 with 1"), sorted(next(events), next(events)));
        peer.call(RpcRequest.of(CLOSE, 0, text("")), recorder());
        next(answers);
        await(() -> peer.connectionCount() == 2);
        sleep(100);
        assertTrue(events.isEmpty(), "losing one connection of three is no event: " + events);
        world.close();
        assertEquals(List.of("game disconnected 1", "world disconnected 2"), sorted(next(events), next(events)));
    }

    @Test void aPeerThatNeverFillsAllSlotsStillHasBothLifecycleEvents() throws Exception {
        AtomicInteger admissions = new AtomicInteger();
        world = start(node(1, "world").listen(LOOPBACK).authenticator((c, id, m) -> admissions.incrementAndGet() == 1));
        game = start(node(2, "game"));
        RpcPeer peer = game.createPeer(1, at(world), 2);
        await(() -> admissions.get() >= 2 && peer.isConnected());
        peer.call(RpcRequest.of(ECHO, text("hi")), recorder());
        assertEquals("ok world got hi from 2", next(answers));
        assertEquals(List.of("game connected 1 with 1", "world connected 2 with 1"), sorted(next(events), next(events)));
        game.removePeer(1);
        assertEquals(List.of("game disconnected 1", "world disconnected 2"), sorted(next(events), next(events)));
    }

    @Test void theApplicationGroupsPeersByWhatTheySayInTheirHandshake() throws Exception {
        Map<Integer, List<Integer>> byService = new ConcurrentHashMap<>();
        world = start(node(1, "world").listen(LOOPBACK).handler(new Handler("world") {
            @Override public void onConnected(RpcPeer rpcPeer) {
                byService.computeIfAbsent(rpcPeer.metadata().get(SERVICE), service -> new CopyOnWriteArrayList<>()).add(rpcPeer.nodeId());
            }
        }));
        for (int id = 2; id <= 4; id++)
            start(node(id, "node" + id).metadata(Metadata.builder().put(SERVICE, id == 4 ? 20 : 10).build())).createPeer(1, at(world));
        await(() -> byService.values().stream().mapToInt(List::size).sum() == 3);
        assertEquals(List.of(2, 3), byService.get(10).stream().sorted().toList());
        assertEquals(List.of(4), byService.get(20));
    }

    /** What a node keeps for a peer goes when the peer does: the handler that took it in also hears the peer leave. */
    @Test void theHandlerClearsWhatItKeptForAPeerThatLeft() throws Exception {
        Map<Integer, Set<Long>> playersOf = new ConcurrentHashMap<>(); // the players each game server has in the world
        world = start(RpcNode.builder().nodeId(1).listen(LOOPBACK).handler(new RpcHandler() {
            @Override public void handleMessage(RpcPeer rpcPeer, Connection connection, Object msg) {
                if (msg instanceof RpcNotify entered)
                    playersOf.computeIfAbsent(rpcPeer.nodeId(), node -> ConcurrentHashMap.newKeySet()).add(entered.routeKey());
            }

            @Override public void onDisconnected(RpcPeer rpcPeer) { playersOf.remove(rpcPeer.nodeId()); }
        }));
        game = start(node(2, "game"));
        RpcNode other = start(node(3, "other"));
        RpcPeer fromGame = game.createPeer(1, at(world)), fromOther = other.createPeer(1, at(world));
        await(() -> fromGame.isConnected() && fromOther.isConnected());
        fromGame.notify(RpcNotify.of(NOTE, 7, text("")));
        fromGame.notify(RpcNotify.of(NOTE, 8, text("")));
        fromOther.notify(RpcNotify.of(NOTE, 9, text("")));
        await(() -> playersOf.equals(Map.of(2, Set.of(7L, 8L), 3, Set.of(9L))));
        game.close(); // as when its process stops or crashes: the world sees its last connection close
        await(() -> playersOf.equals(Map.of(3, Set.of(9L))));
    }

    /** A handler that only receives is a lambda, and hears no peer come or go. */
    @Test void aHandlerThatOnlyReceivesIsALambda() throws Exception {
        world = start(RpcNode.builder().nodeId(1).listen(LOOPBACK).handler((rpcPeer, connection, msg) -> {
            if (msg instanceof RpcRequest request) rpcPeer.reply(connection, RpcResponse.of(request.requestId(), text("pong")));
        }));
        game = start(node(2, "game"));
        RpcPeer peer = game.createPeer(1, at(world));
        assertEquals("game connected 1 with 1", next(events));
        peer.call(RpcRequest.of(ECHO, text("ping")), recorder());
        assertEquals("ok pong", next(answers));
        world.close();
        assertEquals("game disconnected 1", next(events));
        assertTrue(events.isEmpty());
    }

    @Test void aRestartIsToldFromAReconnect() throws Exception {
        world = start(node(1, "world").listen(LOOPBACK));
        Proxy proxy = new Proxy(world.port());
        closeables.add(proxy);
        Backend metrics = new Backend();
        game = start(node(2, "game").redialDelay(Duration.ofMillis(50), Duration.ofMillis(50)).metrics(metrics));
        RpcPeer peer = game.createPeer(1, new InetSocketAddress("127.0.0.1", proxy.port()));
        assertEquals(List.of("game connected 1 with 1", "world connected 2 with 1"), sorted(next(events), next(events)));
        long first = peer.incarnation();

        proxy.cut(); // a reconnect: the same instance
        assertEquals(List.of("game disconnected 1", "world disconnected 2"), sorted(next(events), next(events)));
        assertEquals(List.of("game connected 1 with 1", "world connected 2 with 1"), sorted(next(events), next(events)));
        assertEquals(first, peer.incarnation());

        RpcNode restarted = start(node(1, "world").listen(LOOPBACK));
        proxy.target(restarted.port());
        proxy.cut(); // a restart: a new instance
        await(() -> events.contains("game connected 1 restarted with 1"));
        assertTrue(peer.isConnected());
        assertEquals(restarted.incarnation(), peer.incarnation());
        assertEquals(1, metrics.count("managame.rpc.peer.restarts", "node", "1"));
        assertEquals(2, metrics.count("managame.rpc.peer.disconnects", "node", "1"), "the reconnect and the restart");
        peer.call(RpcRequest.of(ECHO, text("again")), recorder());
        assertEquals("ok world got again from 2", next(answers));
    }

    @Test void aCallMadeAsARestartedPeerConnectsReachesTheNewInstance() throws Exception {
        world = start(node(1, "world").listen(LOOPBACK));
        Proxy proxy = new Proxy(world.port());
        closeables.add(proxy);
        RpcCallback recorder = recorder();
        // A game server registering with the world server whenever it connects, straight from its handler.
        game = start(node(2, "game").redialDelay(Duration.ofMillis(50), Duration.ofMillis(50)).handler(new Handler("game") {
            @Override public void onConnected(RpcPeer rpcPeer) { rpcPeer.call(RpcRequest.of(ECHO, text("register")), recorder); }
        }));
        RpcPeer peer = game.createPeer(1, new InetSocketAddress("127.0.0.1", proxy.port()));
        assertEquals("ok world got register from 2", next(answers));

        RpcNode restarted = start(node(1, "world").listen(LOOPBACK));
        proxy.target(restarted.port());
        proxy.cut();
        assertEquals("ok world got register from 2", next(answers), "the new instance was asked, and its answer counts");
        assertEquals(restarted.incarnation(), peer.incarnation());
    }

    @Test void aNewerInstanceReplacesTheConnectedOneAndAnOlderOneIsRefused() throws Exception {
        record Departure(long incarnation, int connections, Integer service) {}
        BlockingQueue<Departure> departed = new LinkedBlockingQueue<>();
        world = start(node(1, "world").listen(LOOPBACK).handler(new Handler("world") {
            @Override public void onDisconnected(RpcPeer peer) {
                departed.add(new Departure(peer.incarnation(), peer.connectionCount(), peer.metadata().get(SERVICE)));
            }
        }));
        RpcNode older = start(node(2, "older").metadata(Metadata.empty().with(SERVICE, 10))
                .redialDelay(Duration.ofMillis(50), Duration.ofMillis(50)));
        RpcPeer olderPeer = older.createPeer(1, at(world));
        await(() -> world.peer(2) != null && world.peer(2).incarnation() == older.incarnation() && world.peer(2).isConnected());
        world.peer(2).call(RpcRequest.of(HOLD, text("")), Duration.ofSeconds(10), recorder());
        next(held);
        sleep(2);
        RpcNode newer = start(node(2, "newer").metadata(Metadata.empty().with(SERVICE, 20)));
        assertTrue(newer.incarnation() > older.incarnation());
        RpcPeer newerPeer = newer.createPeer(1, at(world));
        assertEquals("fail " + RPC_UNAVAILABLE, next(answers), "the older instance can no longer answer it");
        assertEquals(new Departure(older.incarnation(), 0, 10), departed.poll(5, TimeUnit.SECONDS));
        await(() -> world.peer(2).incarnation() == newer.incarnation() && newerPeer.isConnected());
        assertEquals(20, world.peer(2).metadata().get(SERVICE));
        sleep(300); // the older one keeps dialing and is refused
        assertEquals(newer.incarnation(), world.peer(2).incarnation());
        assertFalse(olderPeer.isConnected());
        world.peer(2).call(RpcRequest.of(ECHO, text("who")), recorder());
        assertEquals("ok newer got who from 1", next(answers));
    }

    @Test void replacementClosesBothConnectionsEvenWithAnEmptySlotBetweenThem() throws Exception {
        world = start(node(1, "world").listen(LOOPBACK));
        try (Socket first = socket(world); Socket third = socket(world); Socket replacement = socket(world)) {
            writeHandshake(first, RpcCodec.VERSION, 2, 0, 3, 10);
            writeHandshake(third, RpcCodec.VERSION, 2, 2, 3, 10);
            assertEquals(0, readFrame(new DataInputStream(first.getInputStream()))[0]);
            assertEquals(0, readFrame(new DataInputStream(third.getInputStream()))[0]);
            assertEquals("world connected 2 with 1", next(events));
            await(() -> world.peer(2).connectionCount() == 2);

            writeHandshake(replacement, RpcCodec.VERSION, 2, 0, 1, 11);
            assertEquals(0, readFrame(new DataInputStream(replacement.getInputStream()))[0]);
            assertEquals("world disconnected 2", next(events));
            assertEquals("world connected 2 restarted with 1", next(events));
            assertEquals(-1, first.getInputStream().read());
            assertEquals(-1, third.getInputStream().read());
            assertEquals(1, world.peer(2).connectionCount());
        }
    }

    /** Allow a new connection to join while the previous one's EventLoop is paused. */
    private RpcPeer connectOnSeparateWorkers(int connections) {
        EventLoopGroup workers = new MultiThreadIoEventLoopGroup(connections + 1, NioIoHandler.newFactory());
        closeables.add(() -> workers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly());
        world = start(node(1, "world").listen(LOOPBACK).serverBootstrap(new ServerBootstrap().group(workers)));
        game = start(node(2, "game").redialDelay(Duration.ofSeconds(10), Duration.ofSeconds(10)));
        RpcPeer peer = game.createPeer(1, at(world), connections);
        await(() -> peer.connectionCount() == connections);
        return peer;
    }

    /** Hold a decoded notify just before dispatch and record the references left after it. */
    private static AtomicInteger holdNotify(NettyConnection connection, CountDownLatch decoded, CountDownLatch release) {
        AtomicInteger references = new AtomicInteger(-1);
        connection.channel().pipeline().addBefore(PipelineNames.CONNECTION, "hold", new ChannelInboundHandlerAdapter() {
            @Override public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
                if (!(msg instanceof RpcNotify notify)) {
                    ctx.fireChannelRead(msg);
                    return;
                }
                decoded.countDown();
                release.await(10, TimeUnit.SECONDS);
                ctx.fireChannelRead(msg);
                references.set(notify.refCnt());
            }
        });
        return references;
    }

    @Test void aDecodedMessageCannotFollowItsReplacementIntoTheHandler() throws Exception {
        RpcPeer older = connectOnSeparateWorkers(2);
        older.call(RpcRequest.of(HOLD, 1, text("connection")), recorder());
        Held first = next(held);
        NettyConnection original = (NettyConnection) first.connection();
        RpcPeer peer = world.peer(2);
        CountDownLatch decoded = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger references = holdNotify(original, decoded, release);
        try {
            assertEquals(WriteStatus.ACCEPTED, older.notify(RpcNotify.of(NOTE, 1, text("old"))));
            assertTrue(decoded.await(5, TimeUnit.SECONDS));
            RpcNode restarted = start(node(2, "replacement"));
            RpcPeer replacement = restarted.createPeer(1, at(world));
            await(replacement::isConnected);
            assertEquals(restarted.incarnation(), peer.incarnation());
            assertFalse(peer.current(original), "the new instance has no slot 1");
            ByteBuf late = text("old answer");
            assertEquals(WriteStatus.INACTIVE, peer.reply(original, RpcResponse.of(first.requestId(), late)));
            assertEquals(0, late.refCnt());
            assertEquals(WriteStatus.ACCEPTED, replacement.notify(RpcNotify.of(NOTE, text("new"))));
        } finally {
            release.countDown();
        }
        assertTrue(original.channel().closeFuture().await(5, TimeUnit.SECONDS));
        assertEquals(0, references.get());
        assertEquals("world notified new from 2", next(seen));
        assertTrue(seen.isEmpty());
    }

    @Test void aReplyFollowsAReplacedSlotInTheSameSession() throws Exception {
        RpcPeer peer = connectOnSeparateWorkers(1);
        peer.call(RpcRequest.of(HOLD, text("first")), recorder());
        Held request = next(held);
        NettyConnection original = (NettyConnection) request.connection();
        CountDownLatch release = new CountDownLatch(1);
        original.channel().eventLoop().execute(() -> {
            try { release.await(10, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        try (Socket replacement = socket(world)) {
            writeHandshake(replacement, RpcCodec.VERSION, 2, 0, 1, game.incarnation());
            DataInputStream in = new DataInputStream(replacement.getInputStream());
            assertEquals(0, readFrame(in)[0]);
            await(() -> !world.peer(2).current(original));
            assertTrue(original.isActive());
            assertEquals(WriteStatus.ACCEPTED, world.peer(2).reply(original, RpcResponse.of(request.requestId(), text("ok"))));
            ByteBuffer response = ByteBuffer.wrap(readFrame(in));
            assertEquals(3, response.get());
            assertEquals(request.requestId(), response.getInt());
        } finally {
            release.countDown();
        }
    }

    @Test void rejectedSecondDialLeavesNoPeerOrRetriesAndTheIdCanBeReused() throws Exception {
        EventLoopGroup workers = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
        closeables.add(() -> workers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly());
        Backend metrics = new Backend();
        AtomicInteger dials = new AtomicInteger();
        Bootstrap bootstrap = new Bootstrap().group(workers).channelFactory(() -> {
            dials.incrementAndGet();
            return new NioSocketChannel();
        });
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").bootstrap(bootstrap).metrics(metrics));
        Set<String> initial = Set.copyOf(metrics.gauges.keySet());
        var first = workers.next();
        workers.next().shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();

        // Keep the first dial queued on the caller's EventLoop until the second one is rejected.
        first.submit(() -> assertThrows(RejectedExecutionException.class, () -> game.createPeer(1, at(world), 2))).sync();
        assertNull(game.peer(1));
        assertEquals(initial, metrics.gauges.keySet());
        first.submit(() -> {}).sync();
        assertEquals(0, dials.get());
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        assertEquals(1, dials.get());
        peer.call(RpcRequest.of(HOLD, text("first")), recorder());
        Held old = next(held);
        assertTrue(game.removePeer(1));
        assertEquals(initial, metrics.gauges.keySet());

        // The next attempt hits the stopped worker. The following one must keep the previous sequence.
        assertThrows(RejectedExecutionException.class, () -> game.createPeer(1, at(world)));
        RpcPeer replacement = game.createPeer(1, at(world));
        await(replacement::isConnected);
        replacement.call(RpcRequest.of(HOLD, text("second")), recorder());
        assertNotEquals(old.requestId(), next(held).requestId());
        assertTrue(game.removePeer(1));
        assertEquals(initial, metrics.gauges.keySet());
    }

    @Test void failedStartupClosesAnEarlyConnectionBeforeItSendsAHandshake() throws Exception {
        AtomicReference<NioSocketChannel> first = new AtomicReference<>();
        EventLoopGroup workers = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory()) {
            private int selections;

            @Override public IoEventLoop next() {
                if (++selections == 2) {
                    await(() -> first.get() != null && first.get().isActive());
                    throw new RejectedExecutionException("second worker unavailable");
                }
                return super.next();
            }
        };
        closeables.add(() -> workers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly());
        Bootstrap bootstrap = new Bootstrap().group(workers).channelFactory(() -> {
            NioSocketChannel channel = new NioSocketChannel();
            first.set(channel);
            return channel;
        });
        game = start(node(2, "game").bootstrap(bootstrap));
        try (ServerSocket listener = new ServerSocket(0, 1, LOOPBACK.getAddress())) {
            listener.setSoTimeout(5000);
            InetSocketAddress address = new InetSocketAddress(LOOPBACK.getAddress(), listener.getLocalPort());
            assertThrows(RejectedExecutionException.class, () -> game.createPeer(1, address, 2));
            try (Socket socket = listener.accept()) {
                socket.setSoTimeout(5000);
                assertEquals(-1, socket.getInputStream().read(), "the abandoned peer never introduced itself");
            }
            assertNull(game.peer(1));
            assertTrue(events.isEmpty());
        }
    }

    @Test void twoNodesMustNotDialEachOther() throws Exception {
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").listen(LOOPBACK));
        RpcPeer peer = game.createPeer(1, at(world));
        await(() -> world.peer(2) != null && world.peer(2).isConnected());
        assertThrows(IllegalStateException.class, () -> world.createPeer(2, at(game)));
        assertThrows(IllegalStateException.class, () -> game.createPeer(1, at(world)));
        assertThrows(IllegalArgumentException.class, () -> game.createPeer(2, at(world)));
        assertThrows(IllegalArgumentException.class, () -> game.createPeer(3, at(world), 0));
        assertTrue(peer.isConnected());
    }

    @Test void aNodeAnsweringUnderAnotherIdIsRefused() throws Exception {
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game"));
        RpcPeer wrong = game.createPeer(5, at(world));
        sleep(300);
        assertFalse(wrong.isConnected());
        await(() -> world.peer(2) == null || !world.peer(2).isConnected()); // the world let it join; the dialing side refused
    }

    @Test void theAuthenticatorDecidesInBothDirections() throws Exception {
        RpcAuthenticator tokens = (connection, nodeId, metadata) -> "secret".equals(metadata.get(TOKEN));
        Metadata secret = Metadata.builder().put(TOKEN, "secret").build();
        world = start(node(1, "world").listen(LOOPBACK).authenticator(tokens).metadata(secret));
        RpcNode stranger = start(node(3, "stranger"));
        RpcPeer refused = stranger.createPeer(1, at(world));
        game = start(node(2, "game").authenticator(tokens).metadata(secret));
        RpcPeer admitted = game.createPeer(1, at(world));
        await(admitted::isConnected);
        sleep(200);
        assertFalse(refused.isConnected());
        assertNull(world.peer(3), "a node refused while dialing in leaves no peer");

        RpcNode picky = start(node(4, "picky").authenticator((connection, nodeId, metadata) -> false));
        RpcPeer refusing = picky.createPeer(1, at(world));
        sleep(200);
        assertFalse(refusing.isConnected(), "the dialing side refuses the dialed node");
    }

    @Test void aRefusedHandshakeReplyCannotConnectOrReplaceAPeer() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK).metrics(metrics).authenticator((connection, id, metadata) -> {
            if (attempts.incrementAndGet() != 2)
                ((NettyConnection) connection).channel().unsafe().outboundBuffer().setUserDefinedWritability(1, false);
            return true;
        }));
        try (Socket first = socket(world)) {
            writeHandshake(first, RpcCodec.VERSION, 2, 0, 1);
            assertEquals(-1, first.getInputStream().read());
            assertTrue(events.isEmpty());
            assertNull(world.peer(2));
        }
        game = start(node(2, "game").metadata(Metadata.empty().with(SERVICE, 10)));
        RpcPeer dialed = game.createPeer(1, at(world));
        await(dialed::isConnected);
        assertEquals(List.of("game connected 1 with 1", "world connected 2 with 1"), sorted(next(events), next(events)));
        RpcPeer peer = world.peer(2);
        peer.call(RpcRequest.of(HOLD, text("waiting")), Duration.ofSeconds(10), recorder());
        Held request = next(held);
        try (Socket replacement = socket(world)) {
            writeHandshake(replacement, RpcCodec.VERSION, 2, 0, 1, game.incarnation() + 1);
            assertEquals(-1, replacement.getInputStream().read());
        }
        assertEquals(2, metrics.count("managame.rpc.handshakes.refused", "reason", "write"));
        assertEquals(game.incarnation(), peer.incarnation());
        assertEquals(10, peer.metadata().get(SERVICE));
        assertTrue(events.isEmpty());
        assertEquals(1, peer.pendingCount());
        dialed.reply(request.connection(), RpcResponse.of(request.requestId(), text("kept")));
        assertEquals("ok kept", next(answers));
    }

    @Test void aRefusedInitialHandshakeClosesAndRedials() throws Exception {
        EventLoopGroup workers = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        closeables.add(() -> workers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly());
        AtomicInteger attempts = new AtomicInteger();
        Bootstrap bootstrap = new Bootstrap().group(workers).channelFactory(() -> {
            NioSocketChannel channel = new NioSocketChannel();
            if (attempts.incrementAndGet() == 1) channel.pipeline().addLast(new ChannelInboundHandlerAdapter() {
                @Override public void channelActive(ChannelHandlerContext ctx) {
                    ctx.channel().unsafe().outboundBuffer().setUserDefinedWritability(1, false);
                    ctx.fireChannelActive();
                }
            });
            return channel;
        });
        game = start(node(2, "game").bootstrap(bootstrap));
        try (ServerSocket listener = new ServerSocket(0, 2, LOOPBACK.getAddress())) {
            listener.setSoTimeout(5000);
            game.createPeer(1, new InetSocketAddress(LOOPBACK.getAddress(), listener.getLocalPort()));
            try (Socket first = listener.accept()) {
                first.setSoTimeout(3000);
                assertEquals(-1, first.getInputStream().read());
            }
            try (Socket retry = listener.accept()) {
                retry.setSoTimeout(3000);
                assertEquals(0, readFrame(new DataInputStream(retry.getInputStream()))[0]);
            }
            assertTrue(events.isEmpty());
        }
    }

    @Test void aHandshakeReplyMustEchoTheDialedSlotAndConnectionCount() throws Exception {
        Backend metrics = new Backend();
        game = start(node(2, "game").metrics(metrics).redialDelay(Duration.ofSeconds(10), Duration.ofSeconds(10)));
        try (ServerSocket listener = new ServerSocket(0, 2, LOOPBACK.getAddress())) {
            listener.setSoTimeout(5000);
            RpcPeer peer = game.createPeer(1, new InetSocketAddress(LOOPBACK.getAddress(), listener.getLocalPort()), 2);
            for (boolean wrongSlot : new boolean[] {true, false}) {
                try (Socket socket = listener.accept()) {
                    socket.setSoTimeout(3000);
                    DataInputStream in = new DataInputStream(socket.getInputStream());
                    ByteBuffer handshake = ByteBuffer.wrap(readFrame(in));
                    handshake.position(14); // skip type, version, node id and incarnation
                    int slot = handshake.getShort();
                    assertEquals(2, handshake.getShort());
                    writeHandshake(socket, RpcCodec.VERSION, 1, wrongSlot ? 1 - slot : slot, wrongSlot ? 2 : 3);
                    assertEquals(-1, in.read());
                }
            }
            assertEquals(2, metrics.count("managame.rpc.handshakes.refused", "reason", "protocol"));
            assertFalse(peer.isConnected());
            assertEquals(0, peer.incarnation());
            assertTrue(events.isEmpty());
        }
    }

    @Test void handshakesAreChecked() throws Exception {
        heartbeat = Duration.ofMillis(100);
        world = start(node(1, "world").listen(LOOPBACK));
        try (Socket socket = socket(world)) {
            writeHandshake(socket, 2, 3, 0, 1);
            assertEquals(-1, socket.getInputStream().read(), "another protocol version");
        }
        try (Socket socket = socket(world)) {
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeInt(1);
            out.writeByte(1); // a heartbeat
            out.flush();
            assertEquals(-1, socket.getInputStream().read(), "a frame before the handshake");
        }
        try (Socket socket = socket(world)) {
            new DataOutputStream(socket.getOutputStream()).writeInt(Integer.MAX_VALUE);
            assertEquals(-1, socket.getInputStream().read(), "a frame longer than the largest");
        }
        try (Socket socket = socket(world)) {
            writeHandshake(socket, 1, 3, 2, 2);
            assertEquals(-1, socket.getInputStream().read(), "slot 2 of 2");
        }
        try (Socket socket = socket(world)) {
            writeHandshake(socket, 1, 1, 0, 1);
            assertEquals(-1, socket.getInputStream().read(), "this node's own id");
        }
        try (Socket socket = socket(world)) {
            writeHandshake(socket, 1, 3, 0, 1);
            assertEquals(0, readFrame(new DataInputStream(socket.getInputStream()))[0], "a good handshake is answered");
            await(() -> world.peer(3) != null && world.peer(3).isConnected());
            writeHandshake(socket, 1, 3, 0, 1);
            assertEquals(-1, socket.getInputStream().read(), "a second handshake on the same connection");
        }
        try (Socket silent = socket(world)) {
            long start = System.nanoTime();
            assertEquals(-1, silent.getInputStream().read(), "a connection that never shakes hands is closed");
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
        }
    }

    @Test void heartbeatsKeepAnIdleConnectionUp() throws Exception {
        heartbeat = Duration.ofMillis(100);
        RpcPeer peer = connect(1);
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        while (System.nanoTime() < end) {
            assertTrue(peer.isConnected() && world.peer(2).isConnected(), "the idle connection was dropped");
            Thread.sleep(10);
        }
        peer.call(RpcRequest.of(ECHO, text("still")), recorder());
        assertEquals("ok world got still from 2", next(answers));
    }

    @Test void theDialingSideDropsAPeerThatStopsAnsweringHeartbeats() throws Exception {
        heartbeat = Duration.ofMillis(100);
        AtomicInteger accepted = new AtomicInteger();
        try (ServerSocket silentNode = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            Thread.ofVirtual().start(() -> { // shakes hands as node 1, then reads and never answers
                while (!silentNode.isClosed()) {
                    try {
                        Socket connection = silentNode.accept();
                        accepted.incrementAndGet();
                        Thread.ofVirtual().start(() -> {
                            try (connection) {
                                readFrame(new DataInputStream(connection.getInputStream()));
                                writeHandshake(connection, 1, 1, 0, 1);
                                connection.getInputStream().transferTo(OutputStream.nullOutputStream());
                            } catch (IOException gone) {}
                        });
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
            game = start(node(2, "game").redialDelay(Duration.ofMillis(50), Duration.ofMillis(50)));
            RpcPeer peer = game.createPeer(1, new InetSocketAddress("127.0.0.1", silentNode.getLocalPort()));
            await(peer::isConnected);
            long start = System.nanoTime();
            await(() -> accepted.get() >= 2); // dropped, and dialed again
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
        }
    }

    @Test void theAcceptingSideClosesADialerThatGoesSilent() throws Exception {
        heartbeat = Duration.ofMillis(100);
        world = start(node(1, "world").listen(LOOPBACK));
        try (Socket socket = socket(world)) {
            writeHandshake(socket, 1, 3, 0, 1); // shakes hands, then sends no heartbeat
            DataInputStream in = new DataInputStream(socket.getInputStream());
            assertEquals(0, readFrame(in)[0]);
            long start = System.nanoTime();
            assertThrows(IOException.class, () -> readFrame(in)); // the world sends nothing more, then closes
            assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2), "closed after three of the world's intervals of 100 ms");
        }
    }

    @Test void theAcceptingSideAnswersHeartbeats() throws Exception {
        world = start(node(1, "world").listen(LOOPBACK));
        try (Socket socket = socket(world)) {
            writeHandshake(socket, 1, 3, 0, 1);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            assertEquals(0, readFrame(in)[0]);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeInt(1);
            out.writeByte(1);
            out.flush();
            byte[] answer = readFrame(in);
            assertEquals(1, answer.length);
            assertEquals(1, answer[0], "a heartbeat back");
        }
    }

    @Test void removingAPeerFailsItsCallsAndStopsDialingIt() throws Exception {
        RpcPeer peer = connect(1);
        peer.call(RpcRequest.of(SILENT, text("")), recorder());
        await(() -> peer.pendingCount() == 1);
        assertTrue(game.removePeer(1));
        assertEquals("on the caller fail " + RPC_UNAVAILABLE, next(answers), "failed by the removal, on its thread");
        assertTrue(events.contains("game disconnected 1"));
        assertFalse(peer.isConnected());
        assertFalse(game.removePeer(1));
        assertNull(game.peer(1));
        await(() -> world.peer(2) != null && !world.peer(2).isConnected());
        peer.call(RpcRequest.of(ECHO, text("")), recorder());
        assertEquals("fail " + RPC_UNAVAILABLE, next(answers));

        RpcPeer dialingIn = world.peer(2);
        assertTrue(world.removePeer(2));
        game.createPeer(1, at(world));
        await(() -> world.peer(2) != null && world.peer(2).isConnected());
        assertNotSame(dialingIn, world.peer(2), "a node dialing in after its removal joins as a new peer");
    }

    @Test void inboundRemovalWaitsForDisconnectBeforeAllowingTheIdToBeReused() throws Exception {
        CountDownLatch disconnecting = new CountDownLatch(1), release = new CountDownLatch(1);
        world = start(node(1, "world").listen(LOOPBACK).handler(new Handler("world") {
            @Override public void onDisconnected(RpcPeer peer) {
                disconnecting.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                super.onDisconnected(peer);
            }
        }));
        game = start(node(2, "game").redialDelay(Duration.ofSeconds(10), Duration.ofSeconds(10)));
        RpcPeer outgoing = game.createPeer(1, at(world), 2);
        await(() -> outgoing.connectionCount() == 2);
        RpcPeer inbound = world.peer(2);
        BlockingQueue<Boolean> removed = new LinkedBlockingQueue<>();
        Thread removal = Thread.ofVirtual().start(() -> removed.add(world.removePeer(2)));
        try {
            assertTrue(disconnecting.await(5, TimeUnit.SECONDS));
            removal.interrupt();
            assertTrue(removal.isAlive());
            assertThrows(IllegalStateException.class, () -> world.createPeer(2, at(world)));
        } finally {
            release.countDown();
        }
        assertTrue(removal.join(Duration.ofSeconds(5)));
        assertTrue(removed.remove());
        assertTrue(removal.isInterrupted());
        assertTrue(events.contains("world disconnected 2"));
        assertFalse(inbound.isConnected());
        assertNull(world.peer(2));
    }

    @Test void closingTheNodeFailsItsCallsAndLaterOnes() throws Exception {
        RpcPeer peer = connect(1);
        peer.call(RpcRequest.of(SILENT, text("")), recorder());
        await(() -> peer.pendingCount() == 1);
        game.close();
        assertEquals("on the caller fail " + RPC_UNAVAILABLE, next(answers));
        game.close();
        peer.call(RpcRequest.of(ECHO, text("")), recorder());
        assertEquals("fail " + RPC_UNAVAILABLE, next(answers), "off the calling thread even once closed");
        assertThrows(IllegalStateException.class, () -> game.createPeer(3, at(world)));
        await(() -> !world.peer(2).isConnected());
    }

    @Test void closingDropsUndispatchedMessagesAndRefusesLateReplies() throws Exception {
        RpcPeer caller = connect(1);
        caller.call(RpcRequest.of(HOLD, text("waiting")), recorder());
        Held request = next(held);
        NettyConnection connection = (NettyConnection) request.connection();
        CountDownLatch decoded = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicInteger references = holdNotify(connection, decoded, release);
        Thread closing;
        try {
            assertEquals(WriteStatus.ACCEPTED, caller.notify(RpcNotify.of(NOTE, text("late"))));
            assertTrue(decoded.await(5, TimeUnit.SECONDS));
            closing = Thread.ofVirtual().start(world::close);
            await(world::isClosed);
            assertTrue(connection.isActive());
            ByteBuf body = text("late answer");
            assertEquals(WriteStatus.INACTIVE, world.peer(2).reply(connection, RpcResponse.of(request.requestId(), body)));
            assertEquals(0, body.refCnt());
        } finally {
            release.countDown();
        }
        assertTrue(closing.join(Duration.ofSeconds(5)));
        assertEquals(0, references.get());
        assertTrue(seen.isEmpty());
        assertEquals("fail " + RPC_UNAVAILABLE, next(answers));
    }

    @Test void closingDuringAuthenticationCannotRegisterANewPeer() throws Exception {
        Backend metrics = new Backend();
        CountDownLatch authenticating = new CountDownLatch(1), resume = new CountDownLatch(1);
        world = start(node(1, "world").listen(LOOPBACK).metrics(metrics).authenticator((connection, id, metadata) -> {
            authenticating.countDown();
            try { return resume.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }));
        try (Socket socket = socket(world)) {
            writeHandshake(socket, RpcCodec.VERSION, 2, 0, 1);
            assertTrue(authenticating.await(5, TimeUnit.SECONDS));
            Thread closing = Thread.ofVirtual().start(world::close);
            try { await(world::isClosed); }
            finally { resume.countDown(); }
            assertTrue(closing.join(Duration.ofSeconds(5)));
            assertEquals(-1, socket.getInputStream().read());
            assertNull(world.peer(2));
            assertTrue(metrics.gauges.isEmpty());
            assertEquals(1, metrics.count("managame.rpc.handshakes.refused", "reason", "closed"));
        }
    }

    @Test void refusedListenerStartupReleasesMetersAndAllowsRetry() throws Exception {
        EventLoopGroup group = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        closeables.add(() -> group.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly());
        Backend metrics = new Backend();
        RpcNode.Builder builder = node(1, "world").listen(LOOPBACK).metrics(metrics)
                .bootstrap(new Bootstrap().group(group)).serverBootstrap(new ServerBootstrap().group(group));
        group.submit(() -> assertThrows(IllegalStateException.class, builder::start)).sync();
        assertTrue(metrics.gauges.isEmpty());
        assertFalse(group.isShuttingDown());
        world = start(builder);
        game = start(node(2, "game"));
        await(game.createPeer(1, at(world))::isConnected);
    }

    @Test void closingOnTheSeparateAcceptorIsRefusedBeforeShutdown() throws Exception {
        EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        EventLoopGroup workers = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        closeables.add(() -> boss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly());
        closeables.add(() -> workers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly());
        world = start(node(1, "world").listen(LOOPBACK).serverBootstrap(new ServerBootstrap().group(boss, workers)));
        boss.submit(() -> assertThrows(IllegalStateException.class, world::close)).sync();
        assertFalse(world.isClosed());
    }

    @Test void blockingCallsAreRefusedOnTheNodesOwnThreads() throws Exception {
        RpcPeer peer = connect(1);
        AtomicReference<Throwable> refused = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        peer.call(RpcRequest.of(ECHO, text("")), (request, response) -> {
            try {
                game.close();
            } catch (IllegalStateException e) {
                refused.set(e);
            }
            done.countDown();
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertTrue(refused.get() instanceof IllegalStateException);

        AtomicReference<Throwable> onTimer = new AtomicReference<>();
        CountDownLatch timedOut = new CountDownLatch(1);
        peer.call(RpcRequest.of(SILENT, text("")), Duration.ofMillis(20), (request, response) -> { // on the time wheel's thread
            try {
                game.close();
            } catch (IllegalStateException e) {
                onTimer.set(e);
            }
            timedOut.countDown();
        });
        assertTrue(timedOut.await(5, TimeUnit.SECONDS));
        assertTrue(onTimer.get() instanceof IllegalStateException);
        peer.call(RpcRequest.of(ECHO, text("open")), recorder());
        assertEquals("ok world got open from 2", next(answers), "the node is still open");
    }

    @Test void callsBeyondTheLimitFail() throws Exception {
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").maxPendingCalls(2));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        for (int i = 0; i < 3; i++) peer.call(RpcRequest.of(SILENT, text("")), recorder());
        assertEquals("fail " + RPC_OVERLOADED, next(answers));
        assertEquals(2, peer.pendingCount());
    }

    @Test void localRefusalsReleaseBodiesAndDrainBeforeTheNextCall() throws Exception {
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").maxPendingCalls(1));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        peer.call(RpcRequest.of(HOLD, text("wait")), recorder());
        Held waiting = next(held);
        RpcCallback refused = recorder();
        for (int i = 0; i < 256; i++) {
            ByteBuf body = text("busy");
            peer.call(RpcRequest.of(ECHO, body), refused);
            assertEquals(0, body.refCnt());
        }
        for (int i = 0; i < 256; i++) assertEquals("fail " + RPC_OVERLOADED, next(answers));
        assertEquals(1, peer.pendingCount());
        world.peer(2).reply(waiting.connection(), RpcResponse.of(waiting.requestId(), text("done")));
        assertEquals("ok done", next(answers));
        peer.call(RpcRequest.of(ECHO, text("again")), recorder());
        assertEquals("ok world got again from 2", next(answers));
        assertEquals(0, peer.pendingCount());
        assertTrue(answers.isEmpty());
    }

    @Test void aFailureMaySayMoreThanItsCode() throws Exception {
        RpcPeer peer = connect(1);
        BlockingQueue<String> failures = new LinkedBlockingQueue<>();
        peer.call(RpcRequest.of(REFUSE, text("")), (request, response) -> failures.add(response.code() + " "
                + response.metadata().get(TRACE) + " " + text(response.body())));
        assertEquals(SOLD_OUT + " t-1 3 of 5", next(failures));
    }

    /** Stands in for a backend: adds up counters, and holds what it reads until it is closed. */
    private static class Backend implements Metrics {
        final Map<String, LongAdder> counts = new ConcurrentHashMap<>();
        final Map<String, DoubleSupplier> gauges = new ConcurrentHashMap<>();

        private static String key(String name, String... tags) { return name + List.of(tags); }

        @Override public Counter counter(String name, String... tags) { return counts.computeIfAbsent(key(name, tags), key -> new LongAdder())::add; }

        @Override public Meter counter(String name, LongSupplier count, String... tags) { return gauge(name, count::getAsLong, tags); }

        @Override public Meter gauge(String name, DoubleSupplier value, String... tags) {
            gauges.put(key(name, tags), value);
            return () -> gauges.remove(key(name, tags));
        }

        /** The calls to {@code node} answered, the last latency bucket counting them all. */
        double answered(int node) { return gauges.get(key("managame.rpc.calls.latency_bucket", "node", String.valueOf(node), "le", "+Inf")).getAsDouble(); }

        long failed(int node, int code) { return count("managame.rpc.calls.failed", "node", String.valueOf(node), "code", FrameworkErrorCodes.name(code)); }

        long count(String name, String... tags) { return counts.get(key(name, tags)).sum(); }

        double gauge(String name, int node) { return gauges.get(key(name, "node", String.valueOf(node))).getAsDouble(); }
    }

    @Test void aPeerReportsItsConnectionsItsWaitingCallsAndItsFailures() throws Exception {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").metrics(metrics).maxPendingCalls(2));
        RpcPeer peer = game.createPeer(1, at(world), 2);
        await(() -> peer.connectionCount() == 2);
        assertEquals(2, metrics.gauge("managame.rpc.peer.connections", 1));

        peer.call(RpcRequest.of(SILENT, text("")), Duration.ofMillis(50), recorder());
        assertEquals("fail " + RPC_TIMEOUT, next(answers));
        for (int i = 0; i < 2; i++) peer.call(RpcRequest.of(SILENT, text("")), recorder());
        assertEquals(2, metrics.gauge("managame.rpc.calls.pending", 1));
        peer.call(RpcRequest.of(SILENT, text("")), recorder());
        assertEquals("fail " + RPC_OVERLOADED, next(answers));

        assertTrue(game.removePeer(1));
        assertEquals(1, metrics.failed(1, RPC_TIMEOUT));
        assertEquals(1, metrics.failed(1, RPC_OVERLOADED));
        assertEquals(2, metrics.failed(1, RPC_UNAVAILABLE), "the two that waited");
        assertTrue(metrics.gauges.keySet().stream().noneMatch(key -> key.contains("node, 1")), "a peer removed lets go of its gauges");
    }

    @Test void failuresFromTheCalleeAreCountedTooButNotAnApplicationsOwn() throws Exception {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").metrics(metrics));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        peer.call(RpcRequest.of(BOOM, text("")), recorder());
        assertEquals("fail " + RPC_HANDLER_ERROR, next(answers));
        peer.call(RpcRequest.of(99, text("")), recorder());
        assertEquals("fail 999", next(answers));
        assertEquals(1, metrics.failed(1, RPC_HANDLER_ERROR));
        assertEquals(5, metrics.counts.keySet().stream().filter(key -> key.startsWith("managame.rpc.calls.failed")).count(), "the framework's codes, none made for the application's");
    }

    @Test void anExpiredReplyCannotWinWhileTheTimerIsLate() throws Exception {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").metrics(metrics));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        CountDownLatch paused = new CountDownLatch(1), resume = new CountDownLatch(1);
        game.timer().newTimeout(ignored -> {
            paused.countDown();
            resume.await(10, TimeUnit.SECONDS);
        }, 1, TimeUnit.MILLISECONDS);
        try {
            assertTrue(paused.await(5, TimeUnit.SECONDS));
            peer.call(RpcRequest.of(HOLD, text("late")), Duration.ofMillis(200), recorder());
            Held request = next(held);
            sleep(250);
            world.peer(2).reply(request.connection(), RpcResponse.of(request.requestId(), text("late")));
            assertEquals("fail " + RPC_TIMEOUT, next(answers));
            assertEquals(0, peer.pendingCount());
            assertEquals(0, metrics.answered(1));
            assertEquals(1, metrics.failed(1, RPC_TIMEOUT));
            assertEquals(1, metrics.count("managame.rpc.replies.unmatched", "node", "1"));
        } finally {
            resume.countDown();
        }
        peer.call(RpcRequest.of(ECHO, text("next")), recorder());
        assertEquals("ok world got next from 2", next(answers));
        assertTrue(answers.isEmpty());
    }

    @Test void duplicateAndLateRepliesAreCountedWithoutCallingBackAgain() throws Exception {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").metrics(metrics));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        peer.call(RpcRequest.of(TWICE, text("")), recorder());
        assertEquals("ok first", next(answers));
        peer.call(RpcRequest.of(HOLD, text("late")), Duration.ofMillis(250), recorder());
        Held late = next(held);
        assertEquals("fail " + RPC_TIMEOUT, next(answers));
        world.peer(2).reply(late.connection(), RpcResponse.of(late.requestId(), text("late")));
        await(() -> metrics.count("managame.rpc.replies.unmatched", "node", "1") == 2);
        assertTrue(answers.isEmpty());
        assertEquals(1, metrics.answered(1));
    }

    @Test void bothSidesReportWhatGoesThroughThem() throws Exception {
        Backend worldMetrics = new Backend(), gameMetrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK).metrics(worldMetrics));
        game = start(node(2, "game").metrics(gameMetrics));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);

        peer.call(RpcRequest.of(ECHO, text("hi")), recorder());
        assertEquals("ok world got hi from 2", next(answers));
        assertEquals(WriteStatus.ACCEPTED, peer.notify(RpcNotify.of(NOTE, text("news"))));
        assertEquals("world notified news from 2", next(seen));

        assertEquals(1, gameMetrics.gauge("managame.rpc.calls.sent", 1));
        assertEquals(1, gameMetrics.answered(1));
        assertTrue(gameMetrics.gauge("managame.rpc.calls.latency_nanos", 1) > 0, "how long the call took");
        assertEquals(1, gameMetrics.count("managame.rpc.notifies.sent", "node", "1"));
        assertEquals(1, worldMetrics.count("managame.rpc.requests.received", "node", "2"));
        assertEquals(1, worldMetrics.count("managame.rpc.notifies.received", "node", "2"));
        assertEquals(gameMetrics.count("managame.rpc.bytes.written"), worldMetrics.count("managame.rpc.bytes.read"));
        assertEquals(worldMetrics.count("managame.rpc.bytes.written"), gameMetrics.count("managame.rpc.bytes.read"));
        await(() -> gameMetrics.gauge("managame.rpc.peer.write_queue_bytes", 1) == 0);

        world.close();
        await(() -> !peer.isConnected());
        assertEquals(WriteStatus.INACTIVE, peer.notify(RpcNotify.of(NOTE, text(""))));
        assertEquals(1, gameMetrics.count("managame.rpc.notifies.refused", "node", "1", "status", "INACTIVE"));
        assertEquals(1, gameMetrics.count("managame.rpc.peer.disconnects", "node", "1"));
    }

    @Test void aCallThatFailsHereIsNotTimed() throws Exception {
        Backend metrics = new Backend();
        game = start(node(2, "game").metrics(metrics));
        RpcPeer peer = game.createPeer(1, new InetSocketAddress("127.0.0.1", 1));
        peer.call(RpcRequest.of(ECHO, text("")), recorder());
        assertEquals("fail " + RPC_UNAVAILABLE, next(answers));
        assertEquals(0, metrics.answered(1));
    }

    @Test void metricsFailuresCannotInterruptAnswersTimeoutsOrDisconnection() throws Exception {
        Backend metrics = new Backend() {
            @Override public Counter counter(String name, String... tags) {
                if (name.endsWith(".failed") || name.endsWith(".disconnects") || name.contains(".bytes."))
                    return amount -> { throw new IllegalStateException(name); };
                return super.counter(name, tags);
            }
        };
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").metrics(metrics));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        peer.call(RpcRequest.of(BOOM, text("")), recorder());
        assertEquals("fail " + RPC_HANDLER_ERROR, next(answers));
        peer.call(RpcRequest.of(SILENT, text("")), Duration.ofMillis(50), recorder());
        assertEquals("fail " + RPC_TIMEOUT, next(answers));
        for (int i = 0; i < 2; i++) peer.call(RpcRequest.of(HOLD, text("")), recorder());
        next(held);
        next(held).connection().close();
        for (int i = 0; i < 2; i++) assertEquals("fail " + RPC_UNAVAILABLE, next(answers));
        assertEquals(0, peer.pendingCount());
    }

    @Test void failingMeterRegistrationAndCloseDoNotPreventPeerCleanup() throws Exception {
        AtomicInteger closed = new AtomicInteger();
        Backend metrics = new Backend() {
            @Override public Counter counter(String name, String... tags) { throw new IllegalStateException(name); }
            @Override public Meter counter(String name, LongSupplier count, String... tags) { throw new IllegalStateException(name); }
            @Override public Meter gauge(String name, DoubleSupplier value, String... tags) {
                return () -> {
                    closed.incrementAndGet();
                    throw new IllegalStateException(name);
                };
            }
        };
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").metrics(metrics));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        peer.call(RpcRequest.of(ECHO, text("hi")), recorder());
        assertEquals("ok world got hi from 2", next(answers));
        game.close();
        assertTrue(closed.get() >= 5, "both node and peer gauges were closed");
        await(() -> !world.peer(2).isConnected());
    }

    @Test void aSlowCallDoesNotInflateTheNumberSent() throws Exception {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").metrics(metrics).maxPendingCalls(4));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        for (int i = 0; i < 3; i++) peer.call(RpcRequest.of(SILENT, text("")), recorder());
        for (int i = 0; i < 32; i++) {
            peer.call(RpcRequest.of(ECHO, text("hi")), recorder());
            assertEquals("ok world got hi from 2", next(answers));
        }
        assertEquals(35, metrics.gauge("managame.rpc.calls.sent", 1));
    }

    @Test void theCalleeCountsAHandlerThatThrows() throws Exception {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK).metrics(metrics));
        game = start(node(2, "game"));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        peer.call(RpcRequest.of(BOOM, text("")), recorder());
        assertEquals("fail " + RPC_HANDLER_ERROR, next(answers));
        assertEquals(1, metrics.count("managame.rpc.handler.failed", "node", "2"));
    }

    @Test void aRefusedConnectionIsCountedByItsReason() {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK).metrics(metrics).authenticator((connection, nodeId, about) -> false));
        game = start(node(2, "game"));
        game.createPeer(1, at(world));
        await(() -> metrics.count("managame.rpc.handshakes.refused", "reason", "admission") > 0);
    }

    @Test void aConnectionThatFallsSilentIsCounted() throws Exception {
        heartbeat = Duration.ofMillis(100);
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK).metrics(metrics));
        try (Socket socket = socket(world)) {
            writeHandshake(socket, 1, 3, 0, 1);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            assertEquals(0, readFrame(in)[0]);
            assertThrows(IOException.class, () -> readFrame(in));
        }
        assertEquals(1, metrics.count("managame.rpc.connections.heartbeat_lost"));
    }

    @Test void aNodeReportsItsTimerAndItsEventLoopsUntilItCloses() {
        Backend metrics = new Backend();
        game = start(node(2, "game").metrics(metrics));
        assertEquals(0, metrics.gauges.get("managame.rpc.timer.pending[]").getAsDouble());
        assertEquals(0, metrics.gauges.get("managame.network.eventloop.pending_tasks[group, rpc]").getAsDouble());
        game.close();
        assertTrue(metrics.gauges.isEmpty());
    }

    /**
     * Two peers join on two EventLoops at once, and the handler hearing each connect, while its peer is being joined,
     * makes the first call to the other: neither may wait for the other.
     */
    @Test void hearingPeersConnectAndCallingEachOthersDoesNotDeadlock() throws Exception {
        EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        EventLoopGroup workers = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory()); // one per connection, in turn
        closeables.add(() -> {
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            workers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        });
        CyclicBarrier together = new CyclicBarrier(2);
        world = start(node(1, "world").serverBootstrap(new ServerBootstrap().group(boss, workers)).listen(LOOPBACK)
                .handler(new Handler("world") {
                    @Override public void onConnected(RpcPeer rpcPeer) {
                        try {
                            together.await(5, TimeUnit.SECONDS); // both are heard at once
                        } catch (Exception e) {
                            answers.add("apart " + e);
                            return;
                        }
                        world.peer(rpcPeer.nodeId() == 2 ? 3 : 2).call(RpcRequest.of(ECHO, text("hi")), recorder());
                    }
                }));
        start(node(2, "first")).createPeer(1, at(world));
        start(node(3, "second")).createPeer(1, at(world));
        assertEquals(List.of("ok first got hi from 1", "ok second got hi from 1"), sorted(next(answers), next(answers)));
    }

    /** An answer written just before the node closes still reaches its caller: close lets what was written go out. */
    @Test void closingLetsWhatWasWrittenGoOut() throws Exception {
        EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        EventLoopGroup worker = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        closeables.add(() -> {
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            worker.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        });
        world = start(node(1, "world").serverBootstrap(new ServerBootstrap().group(boss, worker)).listen(LOOPBACK));
        game = start(node(2, "game"));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        peer.call(RpcRequest.of(HOLD, text("")), Duration.ofSeconds(3), recorder());
        Held request = next(held);

        CountDownLatch release = new CountDownLatch(1);
        worker.execute(() -> { try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } });
        assertEquals(WriteStatus.ACCEPTED, world.peer(2).reply(request.connection(), RpcResponse.of(request.requestId(), text("bye"))));
        Thread closing = Thread.ofVirtual().start(world::close); // queued behind the answer while the EventLoop is held
        sleep(200);
        release.countDown();
        assertEquals("ok bye", next(answers));
        closing.join();
    }

    @Test void aCallThatTimesOutInTheWriteQueueNeverReachesTheServer() throws Exception {
        EventLoopGroup loop = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        closeables.add(() -> loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly());
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").bootstrap(new Bootstrap().group(loop)));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        CountDownLatch release = new CountDownLatch(1);
        loop.execute(() -> { try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } });
        ByteBuf body = text("late");
        try {
            peer.call(RpcRequest.of(HOLD, body), Duration.ofMillis(50), recorder());
            assertEquals("fail " + RPC_TIMEOUT, next(answers));
        } finally {
            release.countDown();
        }
        peer.call(RpcRequest.of(ECHO, text("after")), recorder());
        assertEquals("ok world got after from 2", next(answers));
        assertTrue(held.isEmpty());
        assertEquals(0, body.refCnt());
        assertTrue(answers.isEmpty());
    }

    @Test void disconnectCleanupCannotTakeANewInstancesCall() throws Exception {
        EventLoopGroup boss = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        EventLoopGroup workers = new MultiThreadIoEventLoopGroup(2, NioIoHandler.newFactory());
        closeables.add(() -> {
            boss.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
            workers.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        });
        world = start(node(1, "world").serverBootstrap(new ServerBootstrap().group(boss, workers)).listen(LOOPBACK));
        game = start(node(2, "game"));
        await(game.createPeer(1, at(world))::isConnected);
        RpcPeer peer = world.peer(2);
        CountDownLatch release = new CountDownLatch(1);
        peer.call(RpcRequest.of(HOLD, text("old")), (request, response) -> {
            answers.add("old " + response.code());
            try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        Held current;
        RpcNode replacement;
        try {
            assertEquals("old", next(held).text());
            game.close();
            assertEquals("old " + RPC_UNAVAILABLE, next(answers));
            replacement = start(node(2, "replacement"));
            await(replacement.createPeer(1, at(world))::isConnected);
            peer.call(RpcRequest.of(HOLD, text("new")), recorder());
            current = next(held);
            assertEquals("new", current.text());
        } finally {
            release.countDown();
        }
        for (var worker : workers) worker.submit(() -> {}).sync();
        replacement.peer(1).reply(current.connection(), RpcResponse.of(current.requestId(), text("new")));
        assertEquals("ok new", next(answers));
        assertEquals(0, peer.pendingCount());
    }

    @Test void aHandshakeMustFitBeforeTheNodeStarts() {
        Metadata fits = Metadata.builder().put(TRACE, "a".repeat(36)).build();
        Metadata tooLarge = Metadata.builder().put(TRACE, "a".repeat(37)).build();
        start(node(1, "world").maxFrameLength(64).metadata(fits));
        assertThrows(IllegalArgumentException.class, () -> start(node(2, "game").metadata(tooLarge).maxFrameLength(64)));
    }

    @Test void queuedRepliesRemainVisibleAndDrainEvenAfterTheHighWaterMark() throws Exception {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK).metrics(metrics).serverBootstrap(new ServerBootstrap()
                .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(1024, 2048))));
        game = start(node(2, "game"));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        for (int i = 0; i < 2; i++)
            peer.call(RpcRequest.of(HOLD, text("q")), (r, s) -> answers.add(s.code() + "/" + s.body().readableBytes()));
        Held first = next(held), second = next(held);
        NettyConnection connection = (NettyConnection) first.connection();
        CountDownLatch release = new CountDownLatch(1);
        connection.channel().eventLoop().execute(() -> {
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        });
        try {
            RpcPeer inbound = world.peer(2);
            assertEquals(WriteStatus.ACCEPTED, inbound.reply(connection, RpcResponse.of(first.requestId(), text("a".repeat(4096)))));
            assertFalse(connection.isWritable());
            assertEquals(WriteStatus.ACCEPTED, inbound.reply(connection, RpcResponse.of(second.requestId(), text("b".repeat(4096)))));
            assertTrue(metrics.gauge("managame.rpc.peer.write_queue_bytes", 2) >= 8192);
            assertEquals(1, metrics.count("managame.rpc.replies.busy", "node", "2"));
        } finally {
            release.countDown();
        }
        assertEquals("0/4096", next(answers));
        assertEquals("0/4096", next(answers));
        await(() -> metrics.gauge("managame.rpc.peer.write_queue_bytes", 2) == 0 && connection.isWritable());
    }

    @Test void aBusyConnectionRefusesCallsAndNotifies() throws Exception {
        EventLoopGroup loop = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        closeables.add(() -> loop.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly());
        world = start(node(1, "world").listen(LOOPBACK));
        Backend metrics = new Backend();
        game = start(node(2, "game").metrics(metrics).bootstrap(new Bootstrap().group(loop).channel(NioSocketChannel.class)
                .option(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(1000, 2000))));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        CountDownLatch release = new CountDownLatch(1);
        loop.execute(() -> { try { release.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); } });
        try {
            for (int i = 0; i < 5; i++) peer.notify(RpcNotify.of(NOTE, text("n".repeat(1000)))); // queued while the EventLoop is held
            assertEquals(WriteStatus.NOT_WRITABLE, peer.notify(RpcNotify.of(NOTE, text(""))));
            assertEquals(4, metrics.count("managame.rpc.notifies.refused", "node", "1", "status", "NOT_WRITABLE"), "two fit under the high mark, the others did not");
            assertTrue(metrics.gauge("managame.rpc.peer.write_queue_bytes", 1) >= 2000, "what waits for the EventLoop");
            peer.call(RpcRequest.of(ECHO, text("")), recorder());
        } finally {
            release.countDown();
        }
        assertEquals("fail " + RPC_OVERLOADED, next(answers), "refused, and failed on the EventLoop once it is free");
        await(() -> peer.notify(RpcNotify.of(NOTE, text("again"))) == WriteStatus.ACCEPTED);
    }

    /** A handler that throws on hearing a peer come or go is counted as when it throws on a message; a callback is not. */
    @Test void exceptionsInCallbacksAndOnHearingPeersComeAndGoAreOnlyLogged() throws Exception {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK).metrics(metrics).handler(new Handler("world") {
            @Override public void onConnected(RpcPeer rpcPeer) { throw new AssertionError("connecting"); }

            @Override public void onDisconnected(RpcPeer rpcPeer) { throw new IllegalStateException("disconnecting"); }
        }));
        game = start(node(2, "game"));
        RpcPeer peer = game.createPeer(1, at(world));
        await(() -> peer.isConnected() && world.peer(2) != null && world.peer(2).isConnected());
        await(() -> metrics.count("managame.rpc.handler.failed", "node", "2") == 1);
        peer.call(RpcRequest.of(ECHO, text("")), (request, response) -> { throw new IllegalStateException("callback"); });
        peer.call(RpcRequest.of(ECHO, text("fine")), recorder());
        assertEquals("ok world got fine from 2", next(answers));
        game.close();
        await(() -> metrics.count("managame.rpc.handler.failed", "node", "2") == 2);
    }

    @Test void aBrokenCallCallbackCannotInterruptPeerRemoval() throws Exception {
        RpcPeer peer = connect(1);
        List<Integer> codes = new ArrayList<>();
        RpcCallback callback = (request, response) -> {
            codes.add(response.code());
            if (codes.size() == 1) throw new AssertionError("first callback");
        };
        for (int i = 0; i < 3; i++) {
            peer.call(RpcRequest.of(HOLD, text("waiting")), callback);
            next(held);
        }
        assertTrue(game.removePeer(1));
        assertEquals(List.of(RPC_UNAVAILABLE, RPC_UNAVAILABLE, RPC_UNAVAILABLE), codes);
        assertEquals(0, peer.pendingCount());
        assertFalse(peer.isConnected());
        assertNull(game.peer(1));
    }

    @Test void aBrokenDisconnectCallbackCannotLoseWaitingCalls() throws Exception {
        Backend metrics = new Backend();
        world = start(node(1, "world").listen(LOOPBACK));
        game = start(node(2, "game").metrics(metrics).handler(new Handler("game") {
            @Override public void onDisconnected(RpcPeer peer) { throw new AssertionError("disconnecting"); }
        }));
        RpcPeer peer = game.createPeer(1, at(world));
        await(peer::isConnected);
        peer.call(RpcRequest.of(HOLD, text("waiting")), recorder());
        next(held);
        world.close();
        assertEquals("fail " + RPC_UNAVAILABLE, next(answers));
        assertEquals(1, metrics.count("managame.rpc.handler.failed", "node", "1"));
    }

    @Test void aNullReplyConnectionReleasesTheResponse() {
        RpcPeer peer = connect(1);
        ByteBuf body = text("answer");
        assertThrows(NullPointerException.class, () -> peer.reply(null, RpcResponse.of(1, body)));
        assertEquals(0, body.refCnt());
    }

    @Test void misuseThrowsAndReleases() throws Exception {
        assertThrows(IllegalStateException.class, () -> RpcNode.builder().start());
        assertThrows(IllegalArgumentException.class, () -> RpcNode.builder().maxFrameLength(10));
        assertThrows(IllegalArgumentException.class, () -> RpcNode.builder().maxPendingCalls(0));
        assertThrows(IllegalArgumentException.class, () -> RpcNode.builder().heartbeatInterval(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> RpcResponse.failure(1, 0));
        game = start(node(2, "game"));
        RpcPeer peer = game.createPeer(1, new InetSocketAddress("127.0.0.1", freePort()));
        ByteBuf body = text("x");
        assertThrows(IllegalArgumentException.class, () -> peer.call(RpcRequest.of(ECHO, body), Duration.ZERO, recorder()));
        assertEquals(0, body.refCnt());
        ByteBuf other = text("x");
        assertThrows(NullPointerException.class, () -> peer.call(RpcRequest.of(ECHO, other), null));
        assertEquals(0, other.refCnt());
    }

    @Test void theNodeSaysWhoItIs() {
        game = start(node(2, "game").metadata(Metadata.builder().put(SERVICE, 10).build()));
        assertEquals(2, game.nodeId());
        assertEquals(-1, game.port());
        assertEquals(10, game.metadata().get(SERVICE));
        assertNotEquals(0, game.incarnation());
        assertTrue(game.peers().isEmpty());
        assertSame(null, game.peer(1));
    }

    // Helpers

    /** A proxy between the game and the world, which cuts every connection on demand and may point elsewhere. */
    private static final class Proxy implements AutoCloseable {
        private final ServerSocket server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"));
        private final List<Socket> sockets = new CopyOnWriteArrayList<>();
        private volatile int target;

        Proxy(int target) throws IOException {
            this.target = target;
            Thread.ofVirtual().start(() -> {
                while (!server.isClosed()) {
                    try {
                        Socket in = server.accept();
                        Socket out = new Socket("127.0.0.1", this.target);
                        sockets.add(in);
                        sockets.add(out);
                        pipe(in, out);
                        pipe(out, in);
                    } catch (IOException closed) {
                        return;
                    }
                }
            });
        }

        int port() { return server.getLocalPort(); }

        void target(int port) { target = port; }

        void cut() throws IOException {
            for (Socket socket : sockets) socket.close();
            sockets.clear();
        }

        private static void pipe(Socket from, Socket to) {
            Thread.ofVirtual().start(() -> {
                try (InputStream in = from.getInputStream(); OutputStream out = to.getOutputStream()) {
                    in.transferTo(out);
                } catch (IOException gone) {
                } finally {
                    try {
                        from.close();
                        to.close();
                    } catch (IOException ignored) {}
                }
            });
        }

        @Override public void close() throws IOException {
            server.close();
            cut();
        }
    }

    private static Socket socket(RpcNode node) throws IOException {
        Socket socket = new Socket("127.0.0.1", node.port());
        socket.setSoTimeout(5000);
        return socket;
    }

    /** A handshake frame inside the length framing, with no metadata. */
    private static void writeHandshake(Socket socket, int version, int nodeId, int slot, int slots) throws IOException {
        writeHandshake(socket, version, nodeId, slot, slots, System.currentTimeMillis() * 1000);
    }

    private static void writeHandshake(Socket socket, int version, int nodeId, int slot, int slots, long incarnation) throws IOException {
        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
        out.writeInt(20);
        out.writeByte(0);
        out.writeByte(version);
        out.writeInt(nodeId);
        out.writeLong(incarnation);
        out.writeShort(slot);
        out.writeShort(slots);
        out.writeShort(0);
        out.flush();
    }

    /** The bytes of the next frame, its type first. */
    private static byte[] readFrame(DataInputStream in) throws IOException {
        byte[] frame = new byte[in.readInt()];
        in.readFully(frame);
        return frame;
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static ByteBuf text(String text) { return Unpooled.copiedBuffer(text, StandardCharsets.UTF_8); }

    private static String text(ByteBuf body) { return body.toString(StandardCharsets.UTF_8); }

    private static List<String> sorted(String... items) { return List.of(items).stream().sorted().toList(); }

    private static <T> T next(BlockingQueue<T> queue) throws InterruptedException {
        T item = queue.poll(10, TimeUnit.SECONDS);
        if (item == null) fail("Nothing arrived in time");
        return item;
    }

    private static void await(BooleanSupplier condition) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("Timed out waiting");
            sleep(5);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
