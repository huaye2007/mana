package cn.managame.runtime.http;

import static cn.managame.FrameworkErrorCodes.RUNTIME_CLOSED;
import static cn.managame.FrameworkErrorCodes.RUNTIME_EXECUTION_ERROR;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.managame.FrameworkErrorCodes;
import cn.managame.MetadataKey;
import cn.managame.network.http.HttpInitializer;
import cn.managame.network.netty.NetworkServer;
import cn.managame.runtime.Context;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.TaskInterceptor;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.dispatch.HandleContext;
import cn.managame.runtime.executor.RouteExecutors;
import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.io.IOException;
import java.lang.reflect.Type;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HttpRoutesTest {
    private static final int PLAYER = 1, GUILD = 2, WORLD = 3, ROOM = 4;
    private static final int SOLD_OUT = 10_001;   // the game's own code
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    record Mail(long roleId, String text) {}
    record Notice(long guildId, String text) {}
    record Posted(long guild, String text) {}
    record PayAck(String result) {}

    private final GameRuntime runtime = GameRuntime.builder()
            .domain(PLAYER, RouteExecutors.virtualThreads())
            .domain(GUILD, RouteExecutors.virtualThreads())
            .domain(WORLD, RouteExecutors.striped(1))
            .domain(ROOM, RouteExecutors.striped(1))
            .businessIdDomains(List.of(PLAYER))
            .build();
    private NetworkServer server;

    @Domain(PLAYER)
    class PlayerAdmin {
        @HttpMethod(value = "/mail", routeKey = "roleId") String mail(Mail mail) {
            Context context = Context.current();
            return "mail " + mail.text() + " to " + context.routeKey() + " on domain " + context.domain();
        }
        @HttpMethod(value = "/rank", routeKey = "roleId") void rank(Mail mail) {
            HttpRequestContext context = HttpRequestContext.current();
            // As with a call to another server: the answer comes from a callback after the endpoint returned.
            Thread.ofVirtual().start(() -> runtime.execute(context, later -> later.reply("rank of " + mail.roleId() + " for " + context.businessId())));
        }
    }

    @Domain(value = WORLD, routeKey = 1)
    static class WorldAdmin {
        @HttpMethod(value = "/status", method = "GET") String status(FullHttpRequest request) {
            return "up for " + HttpRequests.query(request, "who");
        }
        @HttpMethod("/size") String size(byte[] body) { return body.length + " bytes"; }
        @HttpMethod("/trace") String trace(HttpRequestContext context, String body) {
            return context.request().headers().get("X-Trace") + " " + body;
        }
        @HttpMethod("/boom") String boom(String body) { throw new IllegalStateException("boom"); }
        @HttpMethod("/sold-out") void soldOut(HttpRequestContext context, String item) { context.fail(SOLD_OUT, item); }
    }

    /** Reads a Mail from the query and the body, as an application's codec does, and anything else as the basic codec. */
    private static final HttpCodec MAILS = new HttpCodec() {
        @Override public Object decode(FullHttpRequest request, Type type) throws Exception {
            return type == Mail.class ? new Mail(HttpRequests.longQuery(request, "roleId"), HttpRequests.text(request)) : HttpCodec.basic().decode(request, type);
        }
        @Override public FullHttpResponse encode(Object result) throws Exception { return HttpCodec.basic().encode(result); }
    };

    @AfterEach void stop() {
        if (server != null) server.close();
        runtime.close();
    }

    private void serve(HttpRoutes routes) {
        server = NetworkServer.start(new InetSocketAddress("127.0.0.1", 0),
                HttpInitializer.http().contextPath("/admin").handler(routes).build());
    }

    private HttpRoutes.Builder routes() {
        return HttpRoutes.builder(runtime).codec(MAILS).register(List.of(new PlayerAdmin(), new WorldAdmin()));
    }

    private HttpResponse<String> send(String method, String path, String body) throws Exception {
        return send(request(method, path, body));
    }

    private HttpRequest.Builder request(String method, String path, String body) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.port() + "/admin" + path))
                .timeout(Duration.ofSeconds(5))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return CLIENT.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** A 200 of JSON, whatever the endpoint answered, as a codec for an API of its own writes it. */
    private static FullHttpResponse json(String body) {
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                Unpooled.copiedBuffer(body, StandardCharsets.UTF_8));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        return response;
    }

    @Test void endpointsArePostAndTakeTheBody() throws Exception {
        serve(routes().build());
        HttpResponse<String> mail = send("POST", "/mail?roleId=1001", "hi");
        assertEquals(200, mail.statusCode());
        assertEquals("mail hi to 1001 on domain " + PLAYER, mail.body());
        assertEquals("3 bytes", send("POST", "/size", "abc").body());
        assertEquals("up for gm", send("GET", "/status?who=gm", null).body(), "a GET endpoint reads the request");
        assertEquals("t1 x", send(request("POST", "/trace", "x").header("X-Trace", "t1")).body(), "the context gives the request");
    }

    @Test void unknownPathsMethodsAndInputsAreRejected() throws Exception {
        serve(routes().build());
        assertEquals(404, send("POST", "/nobody", "x").statusCode());
        HttpResponse<String> wrongMethod = send("GET", "/mail?roleId=1", null);
        assertEquals(405, wrongMethod.statusCode());
        assertEquals("POST", wrongMethod.headers().firstValue("allow").orElseThrow());
        assertEquals(400, send("POST", "/mail", "x").statusCode(), "no role to route by");
        assertEquals(400, send("POST", "/mail?roleId=abc", "x").statusCode(), "not a number");
    }

    @Test void aFailedBatchAddsNeitherNewPathsNorMethodsToExistingPaths() throws Exception {
        @Domain(value = WORLD, routeKey = 1) class Update {
            @HttpMethod("/extra") String extra(String body) { return body; }
            @HttpMethod("/status") String update(String body) { return body; }
        }
        @Domain(value = WORLD, routeKey = 1) class Invalid {
            @HttpMethod("missing-slash") String invalid(String body) { return body; }
        }
        HttpRoutes.Builder builder = HttpRoutes.builder(runtime).register(List.of(new WorldAdmin()));
        Update update = new Update();
        assertThrows(IllegalArgumentException.class, () -> builder.register(List.of(update, new Invalid())));
        assertThrows(IllegalArgumentException.class, () -> builder.register(List.of(update, update)));
        assertThrows(IllegalArgumentException.class, () -> builder.register(List.of(update, new WorldAdmin())));
        serve(builder.register(List.of(update)).build());
        assertEquals("up for gm", send("GET", "/status?who=gm", null).body());
        assertEquals("ready", send("POST", "/status", "ready").body());
        assertEquals("new", send("POST", "/extra", "new").body());
        assertEquals("GET, POST", send("PUT", "/status", "x").headers().firstValue("allow").orElseThrow());
    }

    @Test void aPathsMethodsAndAllowHeaderAreFixedAtBuild() throws Exception {
        @Domain(value = WORLD, routeKey = 1) class Post { @HttpMethod("/status") String update(String body) { return body; } }
        @Domain(value = WORLD, routeKey = 1) class Put { @HttpMethod(value = "/status", method = "PUT") String update(String body) { return body; } }
        HttpRoutes.Builder builder = routes().register(List.of(new Post()));
        serve(builder.build());
        builder.register(List.of(new Put()));
        assertEquals("up for gm", send("GET", "/status?who=gm", null).body());
        assertEquals("ready", send("POST", "/status", "ready").body());
        HttpResponse<String> response = send("PUT", "/status", "offline");
        assertEquals(405, response.statusCode());
        assertEquals("GET, POST", response.headers().firstValue("allow").orElseThrow());
    }

    @Test void aMissingRouteIsRejectedAtRegistration() {
        @Domain(ROOM) class RoomAdmin { @HttpMethod("/room") String room(String body) { return "unreachable"; } }
        @Domain(PLAYER) class PlayerOnly { @HttpMethod("/player") String player(String body) { return "unreachable"; } }
        assertThrows(IllegalArgumentException.class, () -> HttpRoutes.builder(runtime).register(List.of(new RoomAdmin())));
        assertThrows(IllegalArgumentException.class, () -> HttpRoutes.builder(runtime).register(List.of(new PlayerOnly())),
                "even a business id domain needs an explicit key for HTTP");
    }

    @Test void aPathCanStillSelectAnEndpointWithAPrimitiveArgument() throws Exception {
        @Domain(value = PLAYER, routeKey = 1) class Admin {
            @HttpMethod("/double") String twice(int value) { return Integer.toString(value * 2); }
        }
        HttpCodec codec = new HttpCodec() {
            @Override public Object decode(FullHttpRequest request, Type type) {
                assertEquals(int.class, type);
                return Integer.valueOf(HttpRequests.text(request));
            }
            @Override public FullHttpResponse encode(Object result) throws Exception { return HttpCodec.basic().encode(result); }
        };
        serve(HttpRoutes.builder(runtime).codec(codec).register(List.of(new Admin())).build());
        assertEquals("14", send("POST", "/double", "7").body());
    }

    @Test void aMissingBoxedKeyIsBadInputButABrokenGetterIsAServerError() throws Exception {
        record Target(String text) {
            Long roleId() {
                if (text.equals("broken")) throw new NullPointerException("broken getter");
                return text.isEmpty() ? null : Long.valueOf(text);
            }
        }
        @Domain(value = PLAYER, routeKey = 1) class Admin {
            @HttpMethod(value = "/target", routeKey = "roleId") String target(Target target) {
                return Long.toString(Context.current().routeKey());
            }
        }
        HttpCodec codec = new HttpCodec() {
            @Override public Object decode(FullHttpRequest request, Type type) { return new Target(HttpRequests.text(request)); }
            @Override public FullHttpResponse encode(Object result) throws Exception { return HttpCodec.basic().encode(result); }
        };
        serve(HttpRoutes.builder(runtime).codec(codec).register(List.of(new Admin())).build());
        assertEquals(400, send("POST", "/target", "").statusCode());
        assertEquals(400, send("POST", "/target", "0").statusCode());
        assertEquals(500, send("POST", "/target", "broken").statusCode());
        assertEquals("7", send("POST", "/target", "7").body());
    }

    @Test void aFixedRouteHasNoBusinessIdentityAndEachRequestHasItsOwnMetadata() throws Exception {
        MetadataKey<String> trace = MetadataKey.stringKey(1);
        @Domain(value = WORLD, routeKey = 42) class Traced {
            @HttpMethod("/trace") String read(HttpRequestContext context, String body) {
                if ("first".equals(body)) context.put(trace, "t1");
                return context.routeKey() + " " + context.businessId() + " " + context.metadata().get(trace);
            }
        }
        serve(HttpRoutes.builder(runtime).register(List.of(new Traced())).build());
        assertEquals("42 0 t1", send("POST", "/trace", "first").body());
        assertEquals("42 0 null", send("POST", "/trace", "second").body());
    }

    @Test void aFailingEndpointIsAnswered500() throws Exception {
        serve(routes().build());
        HttpResponse<String> response = send("POST", "/boom", "x");
        assertEquals(500, response.statusCode());
        assertEquals(FrameworkErrorCodes.describe(RUNTIME_EXECUTION_ERROR), response.body());
    }

    @Test void anEndpointMayAnswerLaterThroughTheCurrentContext() throws Exception {
        serve(routes().build());
        assertEquals("rank of 7 for 0", send("POST", "/rank?roleId=7", "").body(), "a request acts for no one");
    }

    @Test void requestsTheRuntimeRefusesAreAnswered503() throws Exception {
        serve(routes().build());
        runtime.shutdown();
        assertEquals(503, send("POST", "/mail?roleId=1", "x").statusCode());
    }

    @Test void aCodecReadsArgumentsThatRouteAndShapesResults() throws Exception {
        @Domain(GUILD) class GuildAdmin {
            @HttpMethod(value = "/notice", routeKey = "guildId") Posted notice(Notice notice) { return new Posted(Context.current().routeKey(), notice.text()); }
        }
        HttpCodec json = new HttpCodec() { // a stand-in for a JSON library: "guildId:text" in, JSON out
            @Override public Object decode(FullHttpRequest request, Type type) throws Exception {
                if (type != Notice.class) return HttpCodec.basic().decode(request, type);
                String[] fields = HttpRequests.text(request).split(":", 2);
                return new Notice(Long.parseLong(fields[0]), fields[1]);
            }
            @Override public FullHttpResponse encode(Object result) throws Exception {
                if (!(result instanceof Posted posted)) return HttpCodec.basic().encode(result);
                return json("{\"guild\":" + posted.guild() + ",\"text\":\"" + posted.text() + "\"}");
            }
            @Override public FullHttpResponse encodeFailure(int errorCode, String[] args) {
                return json("{\"error\":" + errorCode + ",\"args\":\"" + String.join(",", args) + "\"}");
            }
        };
        serve(HttpRoutes.builder(runtime).codec(json).register(List.of(new GuildAdmin(), new WorldAdmin())).build());
        HttpResponse<String> posted = send("POST", "/notice", "7:hello");
        assertEquals("{\"guild\":7,\"text\":\"hello\"}", posted.body(), "the guild domain routes by the notice's guildId");
        assertEquals("application/json", posted.headers().firstValue("content-type").orElseThrow());
        assertEquals(400, send("POST", "/notice", "not a notice").statusCode());
        assertEquals("{\"error\":" + RUNTIME_EXECUTION_ERROR + ",\"args\":\"\"}", send("POST", "/boom", "x").body());
        assertEquals("{\"error\":" + SOLD_OUT + ",\"args\":\"sword\"}", send("POST", "/sold-out", "sword").body(),
                "a failure's args reach the codec");
    }

    @Test void aResultGoesThroughTheBasicCodecAsItsDataOrItsFailure() throws Exception {
        @Domain(value = WORLD, routeKey = 1) class Results {
            @HttpMethod("/ok") HttpResult ok(String body) { return HttpResult.ok("got " + body); }
            @HttpMethod("/empty") HttpResult empty(String body) { return HttpResult.ok(null); }
            @HttpMethod("/sold-out") HttpResult soldOut(String body) { return HttpResult.fail(SOLD_OUT, "sold out"); }
            @HttpMethod("/closing") HttpResult closing(String body) { return HttpResult.fail(RUNTIME_CLOSED, "closing"); }
        }
        serve(HttpRoutes.builder(runtime).register(List.of(new Results())).build());
        HttpResponse<String> ok = send("POST", "/ok", "x");
        assertEquals(200, ok.statusCode());
        assertEquals("got x", ok.body());
        HttpResponse<String> empty = send("POST", "/empty", "x");
        assertEquals(200, empty.statusCode());
        assertEquals("", empty.body());
        HttpResponse<String> soldOut = send("POST", "/sold-out", "x");
        assertEquals(500, soldOut.statusCode());
        assertEquals("sold out", soldOut.body(), "its msg is the text");
        assertEquals(503, send("POST", "/closing", "x").statusCode());
    }

    @Test void endpointsAnswerInTheApisShapeOrTheOtherSidesAndFailAlike() throws Exception {
        @Domain(value = WORLD, routeKey = 1) class Api {
            @HttpMethod("/mail") HttpResult mail(String text) { return HttpResult.ok(text); }
            @HttpMethod("/pay/notify") PayAck payNotify(String order) { return new PayAck(order + " paid"); }
            @HttpMethod("/buy") void buy(HttpRequestContext context, String item) { context.fail(SOLD_OUT, item); }
        }
        HttpCodec json = new HttpCodec() {   // a stand-in for a JSON library and the game's messages
            @Override public Object decode(FullHttpRequest request, Type type) throws Exception { return HttpCodec.basic().decode(request, type); }
            @Override public FullHttpResponse encode(Object result) {
                return json(switch (result) {
                    case HttpResult answer -> "{\"code\":" + answer.code() + ",\"data\":\"" + answer.data() + "\",\"msg\":\"" + answer.msg() + "\"}";
                    case PayAck ack -> "{\"result\":\"" + ack.result() + "\"}";
                    default -> throw new IllegalArgumentException("not JSON");
                });
            }
            @Override public FullHttpResponse encodeFailure(int errorCode, String[] args) {
                return encode(HttpResult.fail(errorCode, String.join(",", args) + " is sold out"));
            }
        };
        serve(HttpRoutes.builder(runtime).codec(json).register(List.of(new Api())).build());
        assertEquals("{\"code\":0,\"data\":\"hi\",\"msg\":\"\"}", send("POST", "/mail", "hi").body());
        assertEquals("{\"result\":\"7 paid\"}", send("POST", "/pay/notify", "7").body(), "the endpoint's own type");
        assertEquals("{\"code\":" + SOLD_OUT + ",\"data\":\"null\",\"msg\":\"sword is sold out\"}", send("POST", "/buy", "sword").body(),
                "a failure takes the codec's shape whatever the endpoint returns, with its text from the args");
    }

    @Test void aFailureTheCodecCannotEncodeIsAnswered500() throws Exception {
        HttpCodec broken = new HttpCodec() {
            @Override public Object decode(FullHttpRequest request, Type type) throws Exception { return HttpCodec.basic().decode(request, type); }
            @Override public FullHttpResponse encode(Object result) throws Exception { return HttpCodec.basic().encode(result); }
            @Override public FullHttpResponse encodeFailure(int errorCode, String[] args) throws IOException { throw new IOException("broken"); }
        };
        serve(HttpRoutes.builder(runtime).codec(broken).register(List.of(new WorldAdmin())).build());
        HttpResponse<String> response = send("POST", "/boom", "x");
        assertEquals(500, response.statusCode());
        assertEquals("", response.body());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aNullOrInformationalCodecResponseCannotLeaveARequestUnanswered(boolean informational) throws Exception {
        FullHttpResponse result = informational ? interimResponse() : null;
        FullHttpResponse failure = informational ? interimResponse() : null;
        HttpCodec broken = new HttpCodec() {
            @Override public Object decode(FullHttpRequest request, Type type) throws Exception { return HttpCodec.basic().decode(request, type); }
            @Override public FullHttpResponse encode(Object value) { return result; }
            @Override public FullHttpResponse encodeFailure(int code, String[] args) throws Exception {
                return code == SOLD_OUT ? failure : HttpCodec.super.encodeFailure(code, args);
            }
        };
        serve(HttpRoutes.builder(runtime).codec(broken).register(List.of(new WorldAdmin())).build());
        HttpResponse<String> badResult = send("POST", "/size", "x");
        assertEquals(500, badResult.statusCode());
        assertEquals(FrameworkErrorCodes.describe(RUNTIME_EXECUTION_ERROR), badResult.body());
        HttpResponse<String> badFailure = send("POST", "/sold-out", "x");
        assertEquals(500, badFailure.statusCode());
        assertEquals("", badFailure.body());
        if (informational) {
            assertEquals(0, result.refCnt());
            assertEquals(0, failure.refCnt());
        }
    }

    private static FullHttpResponse interimResponse() {
        return new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CONTINUE, Unpooled.buffer(1));
    }

    @Test void basicCodecReleasesOnlyTheDiscardedReferenceOnFailure() throws Exception {
        var data = Unpooled.directBuffer(8).writeLong(1);
        @Domain(value = WORLD, routeKey = 1) class Shop {
            @HttpMethod("/buy") HttpResult buy(String item) {
                return new HttpResult(SOLD_OUT, data.retain(), "sold out");
            }
        }
        try {
            serve(HttpRoutes.builder(runtime).register(List.of(new Shop())).build());
            HttpResponse<String> response = send("POST", "/buy", "item");
            assertEquals(500, response.statusCode());
            assertEquals("sold out", response.body());
            assertEquals(1, data.refCnt());
        } finally {
            if (data.refCnt() > 0) data.release(data.refCnt());
        }
    }

    @Test void basicCodecReleasesTheUnsupportedPayloadOfASuccess() throws Exception {
        FullHttpResponse payload = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                Unpooled.directBuffer(8).writeLong(1));
        @Domain(value = WORLD, routeKey = 1) class Shop {
            @HttpMethod("/buy") HttpResult buy(String item) { return HttpResult.ok(payload.retain()); }
        }
        try {
            serve(HttpRoutes.builder(runtime).register(List.of(new Shop())).build());
            HttpResponse<String> response = send("POST", "/buy", "item");
            assertEquals(500, response.statusCode());
            assertEquals(FrameworkErrorCodes.describe(RUNTIME_EXECUTION_ERROR), response.body());
            assertEquals(1, payload.refCnt());
        } finally {
            if (payload.refCnt() > 0) payload.release(payload.refCnt());
        }
    }

    @Test void onlyAVoidEndpointAnswersLater() throws Exception {
        @Domain(value = WORLD, routeKey = 1) class Forgetful { @HttpMethod("/forgets") String forgets(String body) { return null; } }
        serve(HttpRoutes.builder(runtime).register(List.of(new Forgetful())).build());
        assertEquals(500, send("POST", "/forgets", "x").statusCode());
    }

    @Test void replyingWithNothingFromAnotherThreadIsAnEmptySuccess() throws Exception {
        @Domain(value = WORLD, routeKey = 1) class Later {
            @HttpMethod("/nothing") void nothing(HttpRequestContext context, String body) { Thread.ofVirtual().start(() -> context.reply(null)); }
        }
        serve(HttpRoutes.builder(runtime).register(List.of(new Later())).build());
        HttpResponse<String> response = send("POST", "/nothing", "x");
        assertEquals(200, response.statusCode());
        assertEquals("", response.body());
    }

    /** Waits for what holds a request to let it go: the exchange when it is handled, the task after it ends. */
    private static void assertReleased(FullHttpRequest request) throws InterruptedException {
        for (int waited = 0; waited < 5000 && request.refCnt() > 0; waited += 10) Thread.sleep(10);
        assertEquals(0, request.refCnt());
    }

    /** An HTTP request's context comes with no metadata: an interceptor puts in it what it reads from the request. */
    @Test void anInterceptorPutsWhatTheEndpointReadsFromItsContext() throws Exception {
        MetadataKey<String> trace = MetadataKey.stringKey(1);
        TaskInterceptor tracing = new TaskInterceptor() {
            @Override public boolean before(Context context) {
                if (context instanceof HttpRequestContext request && request.request().headers().get("X-Trace") instanceof String id)
                    context.put(trace, id);
                return true;
            }
        };
        @Domain(value = WORLD, routeKey = 1) class Traced {
            @HttpMethod("/traced") String traced(String body) { return Context.current().metadata().get(trace) + " " + body; }
        }
        try (GameRuntime traced = GameRuntime.builder().domain(WORLD, RouteExecutors.striped(1))
                .intercept(List.of(tracing)).build()) {
            serve(HttpRoutes.builder(traced).register(List.of(new Traced())).build());
            assertEquals("t1 x", send(request("POST", "/traced", "x").header("X-Trace", "t1")).body());
            assertEquals("null y", send("POST", "/traced", "y").body(), "each request has a context of its own");
        }
    }

    @Test void aRefusalEncodesOnlyTheFirstFailureAndReleasesTheRequest() throws Exception {
        TaskInterceptor gate = new TaskInterceptor() {   // told by the query what to do with the request
            @Override public boolean before(Context context) {
                if (!(context instanceof HttpRequestContext request)) return true;
                String stop = HttpRequests.query(request.request(), "stop");
                if ("throw".equals(stop)) throw new IllegalStateException("broken");
                if ("refuse".equals(stop)) request.fail(SOLD_OUT);
                return stop == null;
            }
        };
        AtomicReference<FullHttpRequest> seen = new AtomicReference<>();
        List<Integer> failures = new CopyOnWriteArrayList<>();
        try (GameRuntime gated = GameRuntime.builder().domain(WORLD, RouteExecutors.striped(1))
                .intercept(List.of(gate)).errorHandler((context, cause) -> {}).build()) {
            HttpCodec seeing = new HttpCodec() {   // sees every request, also one the runtime refuses
                @Override public Object decode(FullHttpRequest request, Type type) throws Exception {
                    seen.set(request);
                    return HttpCodec.basic().decode(request, type);
                }
                @Override public FullHttpResponse encode(Object result) throws Exception { return HttpCodec.basic().encode(result); }
                @Override public FullHttpResponse encodeFailure(int code, String[] args) throws Exception {
                    failures.add(code);
                    return HttpCodec.super.encodeFailure(code, args);
                }
            };
            serve(HttpRoutes.builder(gated).codec(seeing).register(List.of(new WorldAdmin())).build());
            assertEquals(200, send("POST", "/size", "abc").statusCode());
            assertReleased(seen.get());
            assertEquals(500, send("POST", "/boom", "x").statusCode());
            assertReleased(seen.get());
            assertEquals(500, send("POST", "/size?stop=refuse", "abc").statusCode());
            assertReleased(seen.get());
            assertEquals(List.of(RUNTIME_EXECUTION_ERROR, SOLD_OUT), failures);
            assertEquals(500, send("POST", "/size?stop=silent", "abc").statusCode());
            assertReleased(seen.get());
            assertEquals(500, send("POST", "/size?stop=throw", "abc").statusCode());
            assertReleased(seen.get());
            gated.shutdown();
            assertEquals(503, send("POST", "/size", "abc").statusCode());
            assertReleased(seen.get());
            assertEquals(List.of(RUNTIME_EXECUTION_ERROR, SOLD_OUT, RUNTIME_EXECUTION_ERROR, RUNTIME_EXECUTION_ERROR, RUNTIME_CLOSED), failures);
        }
    }

    @Test void concurrentAnswersOnlyEncodeOnceAndDuplicateBuffersAreReleased() throws Exception {
        AtomicInteger encoded = new AtomicInteger();
        CompletableFuture<HttpRequestContext> captured = new CompletableFuture<>();
        @Domain(value = WORLD, routeKey = 1) class Async {
            @HttpMethod("/race") void race(HttpRequestContext context, String body) { captured.complete(context); }
        }
        HttpCodec counting = new HttpCodec() {
            @Override public Object decode(FullHttpRequest request, Type type) { return "x"; }
            @Override public FullHttpResponse encode(Object result) throws Exception {
                encoded.incrementAndGet();
                return HttpCodec.basic().encode(result);
            }
            @Override public FullHttpResponse encodeFailure(int code, String[] args) throws Exception { return encode("first"); }
        };
        serve(HttpRoutes.builder(runtime).codec(counting).register(List.of(new Async())).build());
        var response = CLIENT.sendAsync(request("POST", "/race", "x").build(), HttpResponse.BodyHandlers.ofString());
        HttpRequestContext context = captured.get(5, TimeUnit.SECONDS);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            CyclicBarrier start = new CyclicBarrier(8);
            List<Future<Boolean>> answers = new ArrayList<>();
            for (int i = 0; i < start.getParties(); i++) {
                boolean success = i % 2 == 0;
                answers.add(threads.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return success ? context.reply("first") : context.fail(SOLD_OUT);
                }));
            }
            int sent = 0;
            for (Future<Boolean> answer : answers) if (answer.get(5, TimeUnit.SECONDS)) sent++;
            assertEquals(1, sent);
        }
        assertEquals("first", response.get(5, TimeUnit.SECONDS).body());
        FullHttpResponse raw = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, Unpooled.buffer(1));
        var buffer = Unpooled.buffer(1);
        assertFalse(context.reply(raw));
        assertFalse(context.reply(HttpResult.ok(buffer)));
        assertEquals(0, raw.refCnt());
        assertEquals(0, buffer.refCnt());
        assertEquals(1, encoded.get());
    }

    @Test void aRequestTakenOrResponseGivenAsIsSkipsTheCodec() throws Exception {
        @Domain(value = WORLD, routeKey = 1) class Raw {
            @HttpMethod(value = "/raw", method = "GET") FullHttpResponse raw(FullHttpRequest request) {
                return new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.CREATED,
                        Unpooled.copiedBuffer("for " + HttpRequests.query(request, "who"), StandardCharsets.UTF_8));
            }
        }
        HttpCodec jsonOnly = new HttpCodec() {   // knows its own objects only
            @Override public Object decode(FullHttpRequest request, Type type) { throw new IllegalArgumentException("not JSON"); }
            @Override public FullHttpResponse encode(Object result) { throw new IllegalArgumentException("not JSON"); }
        };
        serve(HttpRoutes.builder(runtime).codec(jsonOnly).register(List.of(new Raw())).build());
        HttpResponse<String> response = send("GET", "/raw?who=gm", null);
        assertEquals(201, response.statusCode());
        assertEquals("for gm", response.body());
    }

    @Domain(value = WORLD, routeKey = 1) static class Duplicate { @HttpMethod(value = "/boom", method = "post") String again(String body) { return ""; } }
    @Domain(value = WORLD, routeKey = 1) static class NoSlash { @HttpMethod("boom") String boom(String body) { return ""; } }
    @Domain(value = WORLD, routeKey = 1) static class WrongContext { @HttpMethod("/x") String x(HandleContext context, String body) { return ""; } }
    @Domain(GUILD) static class Unreadable { @HttpMethod(value = "/x", routeKey = "guildId") String x(Notice notice) { return ""; } }

    @Test void registrationRejectsWhatCannotWork() {
        assertThrows(IllegalArgumentException.class, () -> HttpRoutes.builder(runtime).register(List.of(new WorldAdmin(), new Duplicate())));
        assertThrows(IllegalArgumentException.class, () -> HttpRoutes.builder(runtime).register(List.of(new NoSlash())));
        assertThrows(IllegalArgumentException.class, () -> HttpRoutes.builder(runtime).register(List.of(new WrongContext())));
        assertThrows(IllegalArgumentException.class, () -> HttpRoutes.builder(runtime).register(List.of(new Unreadable())).build(),
                "the basic codec cannot read a Notice");
    }
}
