package cn.managame.ai;

import static cn.managame.FrameworkErrorCodes.AI_CANCELLED;
import static cn.managame.FrameworkErrorCodes.AI_CLOSED;
import static cn.managame.FrameworkErrorCodes.AI_OVERLOADED;
import static cn.managame.FrameworkErrorCodes.AI_PROTOCOL_ERROR;
import static cn.managame.FrameworkErrorCodes.AI_TIMEOUT;
import static cn.managame.FrameworkErrorCodes.AI_UNAVAILABLE;
import static cn.managame.FrameworkErrorCodes.SUCCESS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.Metadata;
import cn.managame.MetadataKey;
import cn.managame.ai.spi.AiDispatcher;
import cn.managame.metrics.Counter;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import cn.managame.network.connection.WriteStatus;
import cn.managame.network.http.HttpInitializer;
import cn.managame.network.netty.NetworkServer;
import cn.managame.network.netty.NetworkTransports;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.DefaultHttpContent;
import io.netty.handler.codec.http.DefaultHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpHeaderValues;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.codec.http.HttpVersion;
import io.netty.handler.codec.http.LastHttpContent;
import io.netty.resolver.AbstractAddressResolver;
import io.netty.resolver.AddressResolver;
import io.netty.resolver.AddressResolverGroup;
import io.netty.util.concurrent.EventExecutor;
import io.netty.util.concurrent.Promise;
import java.lang.reflect.Type;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class AiClientTest {
    private static final MetadataKey<String> TRACE_ID = MetadataKey.stringKey(1);

    record ChatReq(long roleId, String text) {}
    record ChatRes(String reply, String trace, String auth) {}

    private static final AiCodec JACKSON = new AiCodec() {
        private final ObjectMapper mapper = new ObjectMapper();
        @Override public String encode(Object value) throws Exception { return mapper.writeValueAsString(value); }
        @Override public Object decode(String json, Type type) throws Exception {
            return mapper.readValue(json, mapper.constructType(type));
        }
    };

    private NetworkServer httpServer;
    private EventLoopGroup sseGroup;
    private Channel sseChannel;
    private AiClient client;

    @AfterEach void tearDown() {
        if (client != null) client.close();
        if (httpServer != null) httpServer.close();
        if (sseChannel != null) sseChannel.close().syncUninterruptibly();
        if (sseGroup != null) sseGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
    }

    @Test void unaryCallHeadersMetadataDispatcherAndRawString() throws Exception {
        CountDownLatch notifySeen = new CountDownLatch(1);
        AtomicReference<String> notifyBody = new AtomicReference<>();
        AtomicReference<String> notifyTrace = new AtomicReference<>();

        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().contextPath("/api").handler(exchange -> {
                    FullHttpRequest req = exchange.request();
                    String body = req.content().toString(StandardCharsets.UTF_8);
                    String trace = req.headers().get("X-Trace-Id");
                    String auth = req.headers().get("Authorization");
                    switch (exchange.path()) {
                        case "/chat" -> {
                            String resJson = "{\"reply\":\"echo:" + body.replace("\"", "\\\"")
                                    + "\",\"trace\":\"" + trace + "\",\"auth\":\"" + auth + "\"}";
                            respond(exchange, HttpResponseStatus.OK, resJson);
                        }
                        case "/raw" -> respond(exchange, HttpResponseStatus.OK, "{\"raw\":true,\"trace\":\"" + trace + "\"}");
                        case "/events/boss" -> {
                            notifyBody.set(body);
                            notifyTrace.set(trace);
                            notifySeen.countDown();
                            exchange.respond(HttpResponseStatus.NO_CONTENT);
                        }
                        case "/busy" -> respond(exchange, HttpResponseStatus.TOO_MANY_REQUESTS, "rate limited");
                        case "/bad" -> respond(exchange, HttpResponseStatus.BAD_REQUEST, "bad input");
                        case "/down" -> respond(exchange, HttpResponseStatus.INTERNAL_SERVER_ERROR, "oops");
                        default -> exchange.respond(HttpResponseStatus.NOT_FOUND);
                    }
                }).build());

        // Simulate any custom game server framework's ThreadLocal / ScopedValue route context via AiDispatcher
        ScopedValue<String> currentRoute = ScopedValue.newInstance();
        AiDispatcher frameworkDispatcher = new AiDispatcher() {
            @Override public Executor capture(Object explicitCtx) {
                String route = explicitCtx != null ? explicitCtx.toString()
                        : (currentRoute.isBound() ? currentRoute.get() : null);
                if (route == null) throw new IllegalStateException("AI call must run inside a route context");
                return task -> Thread.ofVirtual().name("route-" + route).start(
                        () -> ScopedValue.where(currentRoute, route).run(task));
            }
            @Override public Metadata metadata(Object explicitCtx) {
                String route = explicitCtx != null ? explicitCtx.toString()
                        : (currentRoute.isBound() ? currentRoute.get() : null);
                return route != null ? Metadata.builder().put(TRACE_ID, "trace-" + route).build() : Metadata.empty();
            }
        };

        RecordingMetrics metrics = new RecordingMetrics();
        client = AiClient.builder("http://127.0.0.1:" + httpServer.port() + "/api")
                .codec(JACKSON)
                .dispatcher(frameworkDispatcher)
                .header("Authorization", "Bearer secret")
                .propagate(TRACE_ID, "X-Trace-Id")
                .metrics(metrics, "npc")
                .build();

        // Calling outside an active route context fails fast via AiDispatcher.capture
        assertThrows(IllegalStateException.class,
                () -> client.call("/chat", new ChatReq(7, "outside"), ChatRes.class, r -> {}));

        // Calling inside a route context automatically propagates ambient Metadata and resumes on the captured route
        Thread callerThread = Thread.currentThread();
        AtomicReference<Thread> callbackThread = new AtomicReference<>();
        AtomicReference<String> observedRoute = new AtomicReference<>();
        CompletableFuture<AiResult<ChatRes>> typed = new CompletableFuture<>();

        ScopedValue.where(currentRoute, "player-42").run(() -> {
            assertEquals(WriteStatus.ACCEPTED, client.notify("/events/boss", new ChatReq(42, "boss-dead")));
            client.call("/chat", new ChatReq(42, "hello"), ChatRes.class, res -> {
                callbackThread.set(Thread.currentThread());
                observedRoute.set(currentRoute.get());
                typed.complete(res);
            });
        });

        AiResult<ChatRes> res = typed.get(5, TimeUnit.SECONDS);
        assertTrue(res.isSuccess());
        assertEquals(200, res.status());
        assertEquals("trace-player-42", res.data().trace());
        assertEquals("Bearer secret", res.data().auth());
        assertEquals("player-42", observedRoute.get());
        assertNotEquals(callerThread, callbackThread.get(), "Callback must not run on caller thread");

        assertTrue(notifySeen.await(5, TimeUnit.SECONDS));
        assertTrue(notifyBody.get().contains("boss-dead"));
        assertEquals("trace-player-42", notifyTrace.get());

        // Explicit AiRequest.withContext(...) works from an external entry outside an active thread context
        CompletableFuture<AiResult<String>> raw = new CompletableFuture<>();
        client.call(AiRequest.of("/raw", "{\"hello\":1}").withContext("gm-entry"), String.class, raw::complete);
        assertTrue(raw.get(5, TimeUnit.SECONDS).data().contains("trace-gm-entry"));

        // Status mapping
        assertEquals(AI_OVERLOADED, callWithCtx("gm", "/busy", "{}", String.class).code());
        assertEquals(AI_PROTOCOL_ERROR, callWithCtx("gm", "/bad", "{}", String.class).code());
        assertEquals(AI_UNAVAILABLE, callWithCtx("gm", "/down", "{}", String.class).code());

        assertEquals(5L, metrics.counterValue("managame.ai.client.calls", "client=npc,kind=call"));
        assertEquals(1L, metrics.counterValue("managame.ai.client.calls", "client=npc,kind=notify"));
        assertEquals(1L, metrics.counterValue("managame.ai.client.failures", "client=npc,code=AI_OVERLOADED"));
        assertEquals(1L, metrics.counterValue("managame.ai.client.failures", "client=npc,code=AI_PROTOCOL_ERROR"));
        assertEquals(1L, metrics.counterValue("managame.ai.client.failures", "client=npc,code=AI_UNAVAILABLE"));
    }

    @Test void overloadTimeoutPostHeaderStallCancelAndClose() throws Exception {
        CountDownLatch firstArrived = new CountDownLatch(1);
        CountDownLatch releaseServer = new CountDownLatch(1);
        int ssePort = startSseServer(new CountDownLatch(1), releaseServer);

        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().handler(exchange -> {
                    if ("/slow".equals(exchange.path())) {
                        firstArrived.countDown();
                        Thread.ofVirtual().start(() -> {
                            try {
                                releaseServer.await(5, TimeUnit.SECONDS);
                                respond(exchange, HttpResponseStatus.OK, "late");
                            } catch (InterruptedException ignored) {}
                        });
                    }
                }).build());

        client = AiClient.builder("http://127.0.0.1:" + httpServer.port())
                .maxInFlight(1)
                .timeout(Duration.ofSeconds(5))
                .build();

        CompletableFuture<AiResult<String>> first = new CompletableFuture<>();
        AiCall call1 = client.call("/slow", "{}", String.class, first::complete);
        assertTrue(firstArrived.await(5, TimeUnit.SECONDS));
        assertEquals(1, client.inFlight());

        Thread caller = Thread.currentThread();
        AtomicReference<Thread> rejectThread = new AtomicReference<>();
        CompletableFuture<AiResult<String>> overloaded = new CompletableFuture<>();
        client.call("/slow", "{}", String.class, r -> {
            rejectThread.set(Thread.currentThread());
            overloaded.complete(r);
        });
        assertEquals(AI_OVERLOADED, overloaded.get(5, TimeUnit.SECONDS).code());
        assertNotEquals(caller, rejectThread.get());

        assertTrue(call1.cancel());
        assertFalse(call1.cancel());
        assertEquals(AI_CANCELLED, first.get(5, TimeUnit.SECONDS).code());
        assertEquals(0, client.inFlight());

        CompletableFuture<AiResult<String>> timedOut = new CompletableFuture<>();
        client.call(AiRequest.of("/slow", "{}").withTimeout(Duration.ofMillis(120)), String.class, timedOut::complete);
        assertEquals(AI_TIMEOUT, timedOut.get(5, TimeUnit.SECONDS).code());

        // Unary call where server flushes HTTP 200 headers immediately then hangs mid-body MUST time out and free slot
        try (AiClient bodyStallClient = AiClient.builder("http://127.0.0.1:" + ssePort)
                .maxInFlight(1)
                .timeout(Duration.ofMillis(150))
                .build()) {
            CompletableFuture<AiResult<String>> stalledBody = new CompletableFuture<>();
            bodyStallClient.call("/hang", "{}", String.class, stalledBody::complete);
            assertEquals(AI_TIMEOUT, stalledBody.get(5, TimeUnit.SECONDS).code());
            assertEquals(0, bodyStallClient.inFlight(), "Post-header body timeout must release inFlight slot");
        }

        CompletableFuture<AiResult<String>> aborted = new CompletableFuture<>();
        client.call("/slow", "{}", String.class, aborted::complete);
        client.close();
        assertEquals(AI_CLOSED, aborted.get(5, TimeUnit.SECONDS).code());

        CompletableFuture<AiResult<String>> afterClose = new CompletableFuture<>();
        client.call("/slow", "{}", String.class, afterClose::complete);
        assertEquals(AI_CLOSED, afterClose.get(5, TimeUnit.SECONDS).code());
        assertEquals(WriteStatus.INACTIVE, client.notify("/slow", "{}"));
        releaseServer.countDown();
    }

    @Test void dynamicHeadersCustomExecutorTwoLambdaStreamAndNotifyIsolation() throws Exception {
        AtomicReference<String> lastAuth = new AtomicReference<>();
        CountDownLatch holdNotify = new CountDownLatch(1);
        CountDownLatch notifyArrived = new CountDownLatch(1);
        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().handler(exchange -> {
                    lastAuth.set(exchange.request().headers().get(HttpHeaderNames.AUTHORIZATION));
                    if ("/hold-notify".equals(exchange.path())) {
                        notifyArrived.countDown();
                        Thread.ofVirtual().start(() -> {
                            try {
                                holdNotify.await(5, TimeUnit.SECONDS);
                                respond(exchange, HttpResponseStatus.OK, "ok");
                            } catch (InterruptedException ignored) {}
                        });
                    } else if ("/sse-two".equals(exchange.path())) {
                        FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                                Unpooled.copiedBuffer("event: token\ndata: A\n\nevent: token\ndata: B\n\n", StandardCharsets.UTF_8));
                        res.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream; charset=UTF-8");
                        exchange.respond(res);
                    } else {
                        respond(exchange, HttpResponseStatus.OK, "pong");
                    }
                }).build());

        AtomicReference<String> liveToken = new AtomicReference<>("tok-v1");
        List<String> execThreads = Collections.synchronizedList(new ArrayList<>());
        client = AiClient.builder("http://127.0.0.1:" + httpServer.port())
                .maxInFlight(1)
                .maxNotifyInFlight(1)
                .header("Authorization", () -> "Bearer " + liveToken.get())
                .executor(task -> Thread.ofVirtual().name("custom-ai-exec").start(() -> {
                    execThreads.add(Thread.currentThread().getName());
                    task.run();
                }))
                .build();

        assertEquals("pong", callSync("/ping", "{}", String.class).data());
        assertEquals("Bearer tok-v1", lastAuth.get());
        liveToken.set("tok-v2");
        assertEquals("pong", callSync("/ping", "{}", String.class).data());
        assertEquals("Bearer tok-v2", lastAuth.get());
        assertTrue(execThreads.stream().allMatch("custom-ai-exec"::equals));

        assertEquals(WriteStatus.ACCEPTED, client.notify("/hold-notify", "{}"));
        assertTrue(notifyArrived.await(5, TimeUnit.SECONDS));
        assertEquals(1, client.notifyInFlight());
        assertEquals(WriteStatus.NOT_WRITABLE, client.notify("/hold-notify", "{}"));
        assertEquals("pong", callSync("/ping", "{}", String.class).data());
        holdNotify.countDown();

        List<String> tokens = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<AiResult<Void>> streamDone = new CompletableFuture<>();
        client.stream("/sse-two", "{}", ev -> tokens.add(ev.data()), streamDone::complete);
        assertEquals(SUCCESS, streamDone.get(5, TimeUnit.SECONDS).code());
        assertEquals(List.of("A", "B"), tokens);
    }

    @Test void sharedBootstrapEventLoopSurvivesAiClientClose() throws Exception {
        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().handler(ex -> respond(ex, HttpResponseStatus.OK, "pong")).build());
        EventLoopGroup shared = NetworkTransports.newEventLoopGroup(1, "shared-ai-test");
        try {
            Bootstrap bootstrap = new Bootstrap().group(shared);
            AiClient a = AiClient.builder("http://127.0.0.1:" + httpServer.port()).bootstrap(bootstrap).build();
            AiClient b = AiClient.builder("http://127.0.0.1:" + httpServer.port()).bootstrap(bootstrap).build();
            a.close();
            CompletableFuture<AiResult<String>> res = new CompletableFuture<>();
            b.call("/ping", "{}", String.class, res::complete);
            assertEquals("pong", res.get(5, TimeUnit.SECONDS).data());
            b.close();

            Bootstrap withHandler = new Bootstrap().group(shared).handler(new ChannelInitializer<>() {
                @Override protected void initChannel(Channel ch) {}
            });
            assertThrows(IllegalArgumentException.class,
                    () -> AiClient.builder("http://127.0.0.1:" + httpServer.port()).bootstrap(withHandler));
        } finally {
            shared.shutdownGracefully(0, 1, TimeUnit.SECONDS).syncUninterruptibly();
        }
    }

    record DeltaChunk(String delta, int seq) {}

    @Test void typedSseStreamBackpressureMaxStreamBytesAndNotifyCloseLifecycle() throws Exception {
        CountDownLatch holdNotify = new CountDownLatch(1);
        CountDownLatch notifyArrived = new CountDownLatch(1);
        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().handler(exchange -> {
                    switch (exchange.path()) {
                        case "/typed-sse" -> {
                            String sse = "data: {\"delta\":\"Hello \",\"seq\":1}\n\n"
                                    + "event: token\ndata: {\"delta\":\"world\",\"seq\":2}\n\n"
                                    + "data: [DONE]\n\n";
                            FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                                    Unpooled.copiedBuffer(sse, StandardCharsets.UTF_8));
                            res.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream; charset=UTF-8");
                            exchange.respond(res);
                        }
                        case "/bad-typed-sse" -> {
                            FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                                    Unpooled.copiedBuffer("data: {broken-json\n\n", StandardCharsets.UTF_8));
                            res.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream; charset=UTF-8");
                            exchange.respond(res);
                        }
                        case "/many-sse" -> {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < 160; i++) {
                                sb.append("data: {\"delta\":\"t\",\"seq\":").append(i).append("}\n\n");
                            }
                            sb.append("data: [DONE]\n\n");
                            FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                                    Unpooled.copiedBuffer(sb.toString(), StandardCharsets.UTF_8));
                            res.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream; charset=UTF-8");
                            exchange.respond(res);
                        }
                        case "/slow-notify" -> {
                            notifyArrived.countDown();
                            Thread.ofVirtual().start(() -> {
                                try {
                                    holdNotify.await(5, TimeUnit.SECONDS);
                                    exchange.respond(HttpResponseStatus.NO_CONTENT);
                                } catch (InterruptedException ignored) {}
                            });
                        }
                        default -> exchange.respond(HttpResponseStatus.NOT_FOUND);
                    }
                }).build());

        RecordingMetrics metrics = new RecordingMetrics();
        client = AiClient.builder("http://127.0.0.1:" + httpServer.port())
                .codec(JACKSON)
                .metrics(metrics, "sse")
                .build();

        // 1. Typed SSE stream decodes DTOs off-route and skips bare data: [DONE]
        List<DeltaChunk> chunks = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<AiResult<Void>> typedDone = new CompletableFuture<>();
        client.stream("/typed-sse", "{}", DeltaChunk.class, chunks::add, typedDone::complete);
        assertEquals(SUCCESS, typedDone.get(5, TimeUnit.SECONDS).code());
        assertEquals(List.of(new DeltaChunk("Hello ", 1), new DeltaChunk("world", 2)), chunks);

        // 2. Malformed JSON in typed SSE fails cleanly with AI_PROTOCOL_ERROR
        CompletableFuture<AiResult<Void>> badJsonDone = new CompletableFuture<>();
        client.stream("/bad-typed-sse", "{}", DeltaChunk.class, c -> {}, badJsonDone::complete);
        assertEquals(AI_PROTOCOL_ERROR, badJsonDone.get(5, TimeUnit.SECONDS).code());

        // 3. Backpressure (> STREAM_HIGH_WATER 64 events while slow route consumer pauses) delivers all 160 in order
        CountDownLatch unblockConsumer = new CountDownLatch(1);
        CountDownLatch firstBlocked = new CountDownLatch(1);
        List<Integer> seqs = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<AiResult<Void>> bpDone = new CompletableFuture<>();
        client.stream("/many-sse", "{}", DeltaChunk.class, chunk -> {
            if (chunk.seq() == 0) {
                firstBlocked.countDown();
                try {
                    unblockConsumer.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {}
            }
            seqs.add(chunk.seq());
        }, bpDone::complete);
        assertTrue(firstBlocked.await(5, TimeUnit.SECONDS));
        Thread.sleep(50);
        unblockConsumer.countDown();
        assertEquals(SUCCESS, bpDone.get(5, TimeUnit.SECONDS).code());
        assertEquals(160, seqs.size());
        for (int i = 0; i < 160; i++) assertEquals(i, seqs.get(i));

        // 4. maxStreamBytes bounds total SSE stream size
        try (AiClient byteCapped = AiClient.builder("http://127.0.0.1:" + httpServer.port())
                .maxStreamBytes(128)
                .build()) {
            CompletableFuture<AiResult<Void>> cappedDone = new CompletableFuture<>();
            byteCapped.stream("/many-sse", "{}", ev -> {}, cappedDone::complete);
            assertEquals(AI_PROTOCOL_ERROR, cappedDone.get(5, TimeUnit.SECONDS).code());
        }

        // 5. In-flight notify() is aborted cleanly on close() and releases notifyInFlight immediately
        assertEquals(WriteStatus.ACCEPTED, client.notify("/slow-notify", "{}"));
        assertTrue(notifyArrived.await(5, TimeUnit.SECONDS));
        assertEquals(1, client.notifyInFlight());
        client.close();
        assertEquals(0, client.notifyInFlight());
        assertEquals(1L, metrics.counterValue("managame.ai.client.failures", "client=sse,code=AI_CLOSED"));
        holdNotify.countDown();
    }

    @Test void incrementalSseStreamMidStreamErrorCancelAndTimeout() throws Exception {
        CountDownLatch sendSecondChunk = new CountDownLatch(1);
        CountDownLatch holdForever = new CountDownLatch(1);
        int port = startSseServer(sendSecondChunk, holdForever);

        client = AiClient.builder("http://127.0.0.1:" + port)
                .timeout(Duration.ofSeconds(5))
                .build();

        // 1. Incremental delivery
        CountDownLatch firstEventSeen = new CountDownLatch(1);
        List<AiStreamEvent> received = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<AiResult<Void>> done = new CompletableFuture<>();
        client.stream("/stream", "{}", new AiStreamListener() {
            @Override public void onEvent(AiStreamEvent event) {
                received.add(event);
                firstEventSeen.countDown();
            }
            @Override public void onComplete(AiResult<Void> result) { done.complete(result); }
        });
        assertTrue(firstEventSeen.await(5, TimeUnit.SECONDS), "First SSE chunk must arrive incrementally");
        assertEquals(1, received.size());
        assertEquals(new AiStreamEvent("token", "你", "1"), received.get(0));
        assertFalse(done.isDone());
        sendSecondChunk.countDown();
        assertEquals(SUCCESS, done.get(5, TimeUnit.SECONDS).code());
        assertEquals(2, received.size());
        assertEquals(new AiStreamEvent("token", "好", "2"), received.get(1));

        // 2. Mid-stream SSE event: error after HTTP 200 headers fails stream with AI_UNAVAILABLE
        List<String> partialBeforeErr = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<AiResult<Void>> midErr = new CompletableFuture<>();
        client.stream("/mid-error", "{}", ev -> partialBeforeErr.add(ev.data()), midErr::complete);
        AiResult<Void> midErrRes = midErr.get(5, TimeUnit.SECONDS);
        assertEquals(AI_UNAVAILABLE, midErrRes.code());
        assertEquals(200, midErrRes.status());
        assertEquals("upstream quota exhausted", midErrRes.message());
        assertEquals(List.of("你"), partialBeforeErr);

        // 3. Cancel mid-stream
        CountDownLatch firstHangEvent = new CountDownLatch(1);
        CompletableFuture<AiResult<Void>> cancelled = new CompletableFuture<>();
        AiCall streamCall = client.stream("/hang", "{}", new AiStreamListener() {
            @Override public void onEvent(AiStreamEvent event) { firstHangEvent.countDown(); }
            @Override public void onComplete(AiResult<Void> result) { cancelled.complete(result); }
        });
        assertTrue(firstHangEvent.await(5, TimeUnit.SECONDS));
        assertTrue(streamCall.cancel());
        assertEquals(AI_CANCELLED, cancelled.get(5, TimeUnit.SECONDS).code());

        // 4. Stream total-duration timeout
        CompletableFuture<AiResult<Void>> timedOut = new CompletableFuture<>();
        client.stream(AiRequest.of("/hang", "{}").withTimeout(Duration.ofMillis(150)), new AiStreamListener() {
            @Override public void onEvent(AiStreamEvent event) {}
            @Override public void onComplete(AiResult<Void> result) { timedOut.complete(result); }
        });
        assertEquals(AI_TIMEOUT, timedOut.get(5, TimeUnit.SECONDS).code());

        // 5. Non-2xx SSE error surfaces HTTP status & code cleanly
        CompletableFuture<AiResult<Void>> err = new CompletableFuture<>();
        client.stream("/rate-limit", "{}", new AiStreamListener() {
            @Override public void onEvent(AiStreamEvent event) {}
            @Override public void onComplete(AiResult<Void> result) { err.complete(result); }
        });
        AiResult<Void> errRes = err.get(5, TimeUnit.SECONDS);
        assertEquals(AI_OVERLOADED, errRes.code());
        assertEquals(429, errRes.status());

        // 6. SSE idleTimeout
        List<AiStreamEvent> trickle = Collections.synchronizedList(new ArrayList<>());
        CompletableFuture<AiResult<Void>> trickleDone = new CompletableFuture<>();
        client.stream(AiRequest.of("/trickle", "{}").withTimeout(Duration.ofSeconds(5))
                .withIdleTimeout(Duration.ofMillis(250)), new AiStreamListener() {
            @Override public void onEvent(AiStreamEvent event) { trickle.add(event); }
            @Override public void onComplete(AiResult<Void> result) { trickleDone.complete(result); }
        });
        assertEquals(SUCCESS, trickleDone.get(5, TimeUnit.SECONDS).code());
        assertEquals(4, trickle.size());

        CompletableFuture<AiResult<Void>> idleTimedOut = new CompletableFuture<>();
        client.stream(AiRequest.of("/hang", "{}").withTimeout(Duration.ofSeconds(5))
                .withIdleTimeout(Duration.ofMillis(150)), new AiStreamListener() {
            @Override public void onEvent(AiStreamEvent event) {}
            @Override public void onComplete(AiResult<Void> result) { idleTimedOut.complete(result); }
        });
        assertEquals(AI_TIMEOUT, idleTimedOut.get(5, TimeUnit.SECONDS).code());
        holdForever.countDown();
    }

    @Test void getDeleteQueryParamsAndCustomHttpMethods() throws Exception {
        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().contextPath("/api").handler(exchange -> {
                    FullHttpRequest req = exchange.request();
                    String method = req.method().name();
                    String body = req.content().toString(StandardCharsets.UTF_8);
                    respond(exchange, HttpResponseStatus.OK, method + ":" + req.uri() + ":" + body);
                }).build());

        client = AiClient.builder("http://127.0.0.1:" + httpServer.port() + "/api").build();

        CompletableFuture<AiResult<String>> getRes = new CompletableFuture<>();
        client.call(AiRequest.get("/jobs/42").withQuery("tag", "铁匠 A"), String.class, getRes::complete);
        assertEquals("GET:/api/jobs/42?tag=%E9%93%81%E5%8C%A0%20A:", getRes.get(5, TimeUnit.SECONDS).data());

        CompletableFuture<AiResult<String>> delRes = new CompletableFuture<>();
        client.call(AiRequest.delete("/sessions/" + AiRequest.encodeSegment("npc:2:1001")), String.class, delRes::complete);
        assertEquals("DELETE:/api/sessions/npc%3A2%3A1001:", delRes.get(5, TimeUnit.SECONDS).data());

        CompletableFuture<AiResult<String>> putRes = new CompletableFuture<>();
        client.call(AiRequest.of("/config", "{\"k\":1}").withMethod("PUT"), String.class, putRes::complete);
        assertEquals("PUT:/api/config:{\"k\":1}", putRes.get(5, TimeUnit.SECONDS).data());

        assertThrows(IllegalArgumentException.class,
                () -> client.call("http://bad path with spaces", "{}", String.class, r -> {}));
    }

    @Test void responseBoundsSseEventBoundsAndSingleNonDuplicateHeaders() throws Exception {
        AtomicReference<List<String>> seenAcceptHeaders = new AtomicReference<>();
        AtomicReference<List<String>> seenContentTypes = new AtomicReference<>();
        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().handler(exchange -> {
                    seenAcceptHeaders.set(exchange.request().headers().getAll(HttpHeaderNames.ACCEPT));
                    seenContentTypes.set(exchange.request().headers().getAll(HttpHeaderNames.CONTENT_TYPE));
                    if ("/huge".equals(exchange.path())) {
                        respond(exchange, HttpResponseStatus.OK, "x".repeat(256));
                    } else if ("/huge-sse".equals(exchange.path())) {
                        FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                                Unpooled.copiedBuffer("data: " + "y".repeat(200) + "\n\n", StandardCharsets.UTF_8));
                        res.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream; charset=UTF-8");
                        exchange.respond(res);
                    } else {
                        respond(exchange, HttpResponseStatus.OK, "ok");
                    }
                }).build());

        client = AiClient.builder("http://127.0.0.1:" + httpServer.port())
                .maxResponseBytes(64)
                .maxStreamEventChars(64)
                .header("Accept", "application/vnd.game+json")
                .build();

        // Custom Accept and custom Content-Type replace defaults without sending duplicate headers
        CompletableFuture<AiResult<String>> plainText = new CompletableFuture<>();
        client.call(AiRequest.of("/ok", "raw-text").withHeader("Content-Type", "text/plain; charset=UTF-8"),
                String.class, plainText::complete);
        assertEquals("ok", plainText.get(5, TimeUnit.SECONDS).data());
        assertEquals(List.of("application/vnd.game+json"), seenAcceptHeaders.get());
        assertEquals(List.of("text/plain; charset=UTF-8"), seenContentTypes.get());

        AiResult<String> tooBig = callSync("/huge", "{}", String.class);
        assertEquals(AI_PROTOCOL_ERROR, tooBig.code());

        CompletableFuture<AiResult<Void>> sseTooBig = new CompletableFuture<>();
        client.stream("/huge-sse", "{}", new AiStreamListener() {
            @Override public void onEvent(AiStreamEvent event) {}
            @Override public void onComplete(AiResult<Void> result) { sseTooBig.complete(result); }
        });
        assertEquals(AI_PROTOCOL_ERROR, sseTooBig.get(5, TimeUnit.SECONDS).code());
    }

    @Test void propagatesTimeoutHeaderAndUsesByteCodecFastPath() throws Exception {
        List<String> seenTimeouts = new CopyOnWriteArrayList<>();
        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().handler(exchange -> {
                    String hdr = exchange.request().headers().get(AiClient.TIMEOUT_HEADER);
                    seenTimeouts.add(hdr != null ? hdr : "<absent>");
                    respond(exchange, HttpResponseStatus.OK, "{\"reply\":\"fast\",\"tokens\":3}");
                }).build());

        AtomicInteger byteEncodes = new AtomicInteger();
        AtomicInteger byteDecodes = new AtomicInteger();
        AtomicInteger stringEncodes = new AtomicInteger();
        AtomicInteger stringDecodes = new AtomicInteger();
        AiCodec trackingCodec = new AiCodec() {
            @Override public String encode(Object value) throws Exception {
                stringEncodes.incrementAndGet();
                return AiCodec.basic().encode(value);
            }
            @Override public byte[] encodeBytes(Object value) throws Exception {
                byteEncodes.incrementAndGet();
                return AiCodec.basic().encodeBytes(value);
            }
            @Override public Object decode(String json, Type type) throws Exception {
                stringDecodes.incrementAndGet();
                return AiCodec.basic().decode(json, type);
            }
            @Override public Object decodeBytes(byte[] utf8, Type type) throws Exception {
                byteDecodes.incrementAndGet();
                return AiCodec.basic().decodeBytes(utf8, type);
            }
        };

        client = AiClient.builder("http://127.0.0.1:" + httpServer.port())
                .codec(trackingCodec)
                .timeout(Duration.ofMillis(4500))
                .build();

        AiResult<ChatRes> r1 = callSync("/chat", new ChatReq(1L, "hi"), ChatRes.class);
        assertEquals("fast", r1.data().reply());

        CompletableFuture<AiResult<ChatRes>> r2Future = new CompletableFuture<>();
        client.call(AiRequest.of("/chat", new ChatReq(1L, "fast")).withTimeout(Duration.ofMillis(1200)),
                ChatRes.class, r2Future::complete);
        assertEquals("fast", r2Future.get(5, TimeUnit.SECONDS).data().reply());

        assertEquals(List.of("4500", "1200"), seenTimeouts);
        assertEquals(2, byteEncodes.get());
        assertEquals(2, byteDecodes.get());
        assertEquals(0, stringEncodes.get());
        assertEquals(0, stringDecodes.get());

        try (AiClient noHeaderClient = AiClient.builder("http://127.0.0.1:" + httpServer.port())
                .timeoutHeader(null)
                .build()) {
            CompletableFuture<AiResult<ChatRes>> r3 = new CompletableFuture<>();
            noHeaderClient.call("/chat", new ChatReq(1L, "plain"), ChatRes.class, r3::complete);
            assertEquals("fast", r3.get(5, TimeUnit.SECONDS).data().reply());
        }
        assertEquals("<absent>", seenTimeouts.get(2));
    }

    @Test void waitsForTheFinalResponseAfterEarlyHints() throws Exception {
        int port = startSseServer(new CountDownLatch(0), new CountDownLatch(0));
        client = AiClient.builder("http://127.0.0.1:" + port).build();
        AiResult<String> result = callSync("/hints", "{}", String.class);
        assertEquals(200, result.status());
        assertEquals("ok", result.data());
    }

    @Test void unaryCallsReturnOnlyReceivedBytesAndLimitChunkedBodies() throws Exception {
        int port = startSseServer(new CountDownLatch(0), new CountDownLatch(0));
        client = AiClient.builder("http://127.0.0.1:" + port).build();
        String expected = "id: 1\nevent: token\ndata: 你\n\nid: 2\nevent: token\ndata: c2\n\n"
                + "id: 3\nevent: token\ndata: c3\n\nid: 4\nevent: token\ndata: c4\n\n";
        byte[] body = callSync("/trickle", "{}", byte[].class).data();
        assertEquals(expected, new String(body, StandardCharsets.UTF_8));
        client.close();
        client = AiClient.builder("http://127.0.0.1:" + port).maxResponseBytes(32).build();
        assertEquals(AI_PROTOCOL_ERROR, callSync("/stream", "{}", byte[].class).code());
    }

    @Test void streamRequiresAnEventStreamResponse() throws Exception {
        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().handler(exchange -> respond(exchange, HttpResponseStatus.OK, "{\"error\":\"busy\"}")).build());
        client = AiClient.builder("http://127.0.0.1:" + httpServer.port()).build();
        CompletableFuture<AiResult<Void>> done = new CompletableFuture<>();
        client.stream("/stream", "{}", ev -> {}, done::complete);
        AiResult<Void> result = done.get(5, TimeUnit.SECONDS);
        assertEquals(AI_PROTOCOL_ERROR, result.code());
        assertEquals(200, result.status());
    }

    @Test void largeDecodesLeaveTheLoopFreeAndKeepStreamEventsInOrder() throws Exception {
        CountDownLatch decoding = new CountDownLatch(1), release = new CountDownLatch(1);
        List<Object> sockets = new CopyOnWriteArrayList<>();
        String large = "{\"reply\":\"" + "x".repeat(80_000) + "\"}";
        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().handler(exchange -> {
                    sockets.add(exchange.remoteAddress());
                    switch (exchange.path()) {
                        case "/stream" -> {
                            String sse = "data: " + large + "\n\ndata: {\"reply\":\"last\"}\n\n";
                            FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                                    Unpooled.copiedBuffer(sse, StandardCharsets.UTF_8));
                            response.headers().set(HttpHeaderNames.CONTENT_TYPE, "Text/Event-Stream; charset=utf-8");
                            exchange.respond(response);
                        }
                        case "/large" -> respond(exchange, HttpResponseStatus.OK, large);
                        default -> respond(exchange, HttpResponseStatus.OK, "ok");
                    }
                }).build());
        sseGroup = NetworkTransports.newEventLoopGroup(1, "test-ai");
        AiCodec tracking = new AiCodec() {
            @Override public String encode(Object value) throws Exception { return JACKSON.encode(value); }
            @Override public Object decode(String json, Type type) throws Exception {
                if (json.length() > 65_536) {
                    if (sseGroup.next().inEventLoop()) throw new AssertionError("large decode on EventLoop");
                    if (release.getCount() == 0) {
                        // SSE has already reached EOF. Only the total timeout applies to decoding.
                        Thread.sleep(500);
                    } else {
                        decoding.countDown();
                        if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("decode timed out");
                    }
                }
                return JACKSON.decode(json, type);
            }
        };
        client = AiClient.builder("http://127.0.0.1:" + httpServer.port())
                .bootstrap(new Bootstrap().group(sseGroup)).codec(tracking).build();
        CompletableFuture<AiResult<ChatRes>> first = new CompletableFuture<>();
        AiCall pending = client.call("/large", "{}", ChatRes.class, first::complete);
        try {
            assertTrue(decoding.await(3, TimeUnit.SECONDS));
            assertEquals("ok", callSync("/fast", "{}", String.class).data());
            assertTrue(pending.cancel());
            assertEquals(AI_CANCELLED, first.get(5, TimeUnit.SECONDS).code());
            assertEquals("ok", callSync("/next", "{}", String.class).data());
            assertEquals(1, sockets.stream().distinct().count());
        } finally {
            release.countDown();
        }
        assertEquals(large, callSync("/large", "{}", String.class).data());
        List<Integer> lengths = new ArrayList<>();
        CompletableFuture<AiResult<Void>> done = new CompletableFuture<>();
        client.stream(AiRequest.of("/stream", "{}").withIdleTimeout(Duration.ofMillis(250)),
                ChatRes.class, event -> lengths.add(event.reply().length()), done::complete);
        assertEquals(SUCCESS, done.get(5, TimeUnit.SECONDS).code());
        assertEquals(List.of(80_000, 4), lengths);
    }

    @Test void resolvesHostPerNewConnectionInsteadOfCachingAtBuild() throws Exception {
        httpServer = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().handler(exchange -> {
                    FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                            Unpooled.copiedBuffer("v1:" + exchange.request().headers().get(HttpHeaderNames.HOST),
                                    StandardCharsets.UTF_8));
                    if ("/rotate".equals(exchange.path())) {
                        res.headers().set(HttpHeaderNames.CONNECTION, HttpHeaderValues.CLOSE);
                    }
                    exchange.respond(res);
                }).build());

        try (NetworkServer server2 = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().handler(exchange -> respond(exchange, HttpResponseStatus.OK,
                        "v2:" + exchange.request().headers().get(HttpHeaderNames.HOST))).build())) {
            AtomicInteger targetPort = new AtomicInteger(httpServer.port());
            AtomicInteger resolutions = new AtomicInteger();
            AddressResolverGroup<InetSocketAddress> dynamicResolver = new AddressResolverGroup<>() {
                @Override protected AddressResolver<InetSocketAddress> newResolver(EventExecutor executor) {
                    return new AbstractAddressResolver<>(executor, InetSocketAddress.class) {
                        @Override protected boolean doIsResolved(InetSocketAddress address) {
                            return !address.isUnresolved();
                        }
                        @Override protected void doResolve(InetSocketAddress address, Promise<InetSocketAddress> promise) {
                            resolutions.incrementAndGet();
                            promise.setSuccess(new InetSocketAddress("127.0.0.1", targetPort.get()));
                        }
                        @Override protected void doResolveAll(InetSocketAddress address, Promise<List<InetSocketAddress>> promise) {
                            promise.setSuccess(List.of(new InetSocketAddress("127.0.0.1", targetPort.get())));
                        }
                    };
                }
            };

            client = AiClient.builder("http://localhost:18081")
                    .bootstrap(new Bootstrap().resolver(dynamicResolver))
                    .build();
            assertEquals(0, resolutions.get(), "build() must not resolve or cache the endpoint IP eagerly");

            assertEquals("v1:localhost:18081", callSync("/keep", "{}", String.class).data());
            assertEquals(1, resolutions.get());
            assertEquals("v1:localhost:18081", callSync("/keep", "{}", String.class).data());
            assertEquals(1, resolutions.get(), "keep-alive reuse must not re-dial");

            assertEquals("v1:localhost:18081", callSync("/rotate", "{}", String.class).data());
            targetPort.set(server2.port());

            assertEquals("v2:localhost:18081", callSync("/keep", "{}", String.class).data());
            assertEquals(2, resolutions.get(), "new connection must re-resolve host to the updated backend IP");
        }
    }

    private <T> AiResult<T> callSync(String path, Object body, Class<T> type) throws Exception {
        CompletableFuture<AiResult<T>> f = new CompletableFuture<>();
        client.call(path, body, type, f::complete);
        return f.get(5, TimeUnit.SECONDS);
    }

    private <T> AiResult<T> callWithCtx(Object ctx, String path, Object body, Class<T> type) throws Exception {
        CompletableFuture<AiResult<T>> f = new CompletableFuture<>();
        client.call(AiRequest.of(path, body).withContext(ctx), type, f::complete);
        return f.get(5, TimeUnit.SECONDS);
    }

    private static void respond(cn.managame.network.http.HttpExchange exchange, HttpResponseStatus status, String body) {
        FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status,
                Unpooled.copiedBuffer(body, StandardCharsets.UTF_8));
        res.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json; charset=UTF-8");
        exchange.respond(res);
    }

    private int startSseServer(CountDownLatch sendSecond, CountDownLatch holdForever) {
        sseGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(sseGroup)
                .channel(NioServerSocketChannel.class)
                .childHandler(new ChannelInitializer<SocketChannel>() {
                    @Override protected void initChannel(SocketChannel ch) {
                        ch.pipeline().addLast(new HttpServerCodec(), new HttpObjectAggregator(65536),
                                new SimpleChannelInboundHandler<FullHttpRequest>() {
                                    @Override protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
                                        if ("/hints".equals(req.uri())) {
                                            ctx.write(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.valueOf(103)));
                                            FullHttpResponse reply = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                                                    Unpooled.copiedBuffer("ok", StandardCharsets.UTF_8));
                                            reply.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, 2);
                                            ctx.writeAndFlush(reply);
                                            return;
                                        }
                                        if ("/rate-limit".equals(req.uri())) {
                                            FullHttpResponse res = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                                                    HttpResponseStatus.TOO_MANY_REQUESTS,
                                                    Unpooled.copiedBuffer("slow down", StandardCharsets.UTF_8));
                                            res.headers().setInt(HttpHeaderNames.CONTENT_LENGTH, res.content().readableBytes());
                                            ctx.writeAndFlush(res);
                                            return;
                                        }
                                        DefaultHttpResponse headers = new DefaultHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
                                        headers.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/event-stream; charset=UTF-8");
                                        headers.headers().set(HttpHeaderNames.TRANSFER_ENCODING, HttpHeaderValues.CHUNKED);
                                        ctx.write(headers);
                                        ctx.writeAndFlush(new DefaultHttpContent(
                                                Unpooled.copiedBuffer("id: 1\nevent: token\ndata: 你\n\n", StandardCharsets.UTF_8)));
                                        Thread.ofVirtual().start(() -> {
                                            try {
                                                if ("/stream".equals(req.uri())) {
                                                    sendSecond.await(5, TimeUnit.SECONDS);
                                                    ctx.channel().eventLoop().execute(() -> {
                                                        ctx.write(new DefaultHttpContent(
                                                                Unpooled.copiedBuffer("id: 2\nevent: token\ndata: 好\n\n", StandardCharsets.UTF_8)));
                                                        ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
                                                    });
                                                } else if ("/mid-error".equals(req.uri())) {
                                                    ctx.channel().eventLoop().execute(() -> {
                                                        ctx.write(new DefaultHttpContent(
                                                                Unpooled.copiedBuffer("event: error\ndata: upstream quota exhausted\n\n",
                                                                        StandardCharsets.UTF_8)));
                                                        ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT);
                                                    });
                                                } else if ("/trickle".equals(req.uri())) {
                                                    for (int i = 2; i <= 4; i++) {
                                                        Thread.sleep(90);
                                                        int idx = i;
                                                        ctx.channel().eventLoop().execute(() -> ctx.writeAndFlush(
                                                                new DefaultHttpContent(Unpooled.copiedBuffer(
                                                                        "id: " + idx + "\nevent: token\ndata: c" + idx + "\n\n",
                                                                        StandardCharsets.UTF_8))));
                                                    }
                                                    ctx.channel().eventLoop().execute(() -> ctx.writeAndFlush(LastHttpContent.EMPTY_LAST_CONTENT));
                                                } else {
                                                    holdForever.await(5, TimeUnit.SECONDS);
                                                    ctx.close();
                                                }
                                            } catch (InterruptedException ignored) {}
                                        });
                                    }
                                });
                    }
                });
        sseChannel = bootstrap.bind("127.0.0.1", 0).syncUninterruptibly().channel();
        return ((InetSocketAddress) sseChannel.localAddress()).getPort();
    }

    static final class RecordingMetrics implements Metrics {
        private final Map<String, AtomicInteger> counters = new ConcurrentHashMap<>();

        @Override public Counter counter(String name, String... tags) {
            AtomicInteger c = counters.computeIfAbsent(key(name, tags), k -> new AtomicInteger());
            return amount -> c.addAndGet((int) amount);
        }

        @Override public Meter counter(String name, LongSupplier total, String... tags) { return () -> {}; }
        @Override public Meter gauge(String name, DoubleSupplier value, String... tags) { return () -> {}; }

        long counterValue(String name, String tagString) {
            AtomicInteger c = counters.get(name + "|" + tagString);
            return c == null ? 0L : c.get();
        }

        private static String key(String name, String... tags) {
            StringBuilder sb = new StringBuilder(name).append('|');
            for (int i = 0; i < tags.length; i += 2) {
                if (i > 0) sb.append(',');
                sb.append(tags[i]).append('=').append(tags[i + 1]);
            }
            return sb.toString();
        }
    }
}
