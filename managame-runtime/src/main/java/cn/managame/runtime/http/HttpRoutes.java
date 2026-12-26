package cn.managame.runtime.http;

import static cn.managame.FrameworkErrorCodes.RUNTIME_EXECUTION_ERROR;

import cn.managame.network.http.HttpExchange;
import cn.managame.network.http.HttpHandler;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameRuntimeException;
import cn.managame.runtime.GameTask;
import cn.managame.runtime.Route;
import cn.managame.runtime.annotation.AnnotatedMethod;
import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaderNames;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;
import java.lang.System.Logger.Level;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Runs HTTP requests on their {@link HttpMethod} endpoints as game tasks. It is the HttpHandler of an HTTP
 * listener; endpoints are registered once by passing the objects that declare them:
 *
 * <pre>{@code
 * @Domain(PLAYER)
 * class PlayerAdmin {
 *     @HttpMethod(value = "/mail", routeKey = "roleId") String mail(SendMail mail) { ... }
 * }
 * HttpRoutes routes = HttpRoutes.builder(runtime)
 *         .codec(json)
 *         .register(List.of(playerAdmin))
 *         .build();
 * NetworkServer.start(8080, HttpInitializer.http().contextPath("/admin").handler(routes).build());
 * }</pre>
 *
 * The codec reads an endpoint's argument from the request, normally its body; an endpoint taking a FullHttpRequest
 * gets the request itself, without the codec. The request then runs in the
 * endpoint's domain. The annotated member of the argument takes priority over the fixed key of the Domain.
 * It acts for no one, its business type and id being 0: an endpoint reads whom it is about from
 * its argument. Unknown paths are answered with 404, other methods with 405, an argument the codec cannot read with
 * 400, and so is a route that cannot be found because of IllegalArgumentException. The request stays readable until
 * the endpoint returns. A request the runtime refuses is answered with the codec's failure response.
 */
public final class HttpRoutes implements HttpHandler {
    private static final System.Logger LOG = System.getLogger("cn.managame.runtime.http");
    private final GameRuntime runtime;
    private final Map<String, Path> paths;
    private final HttpCodec codec;

    private HttpRoutes(Builder b) {
        runtime = b.runtime;
        Map<String, Path> copy = new HashMap<>();
        b.endpoints.forEach((path, methods) -> copy.put(path, new Path(Map.copyOf(methods), String.join(", ", methods.keySet()))));
        paths = Map.copyOf(copy);
        codec = b.codec;
        LOG.log(Level.INFO, () -> "HTTP routes with " + paths.values().stream().mapToInt(path -> path.methods().size()).sum() + " endpoints");
        paths.forEach((path, routes) -> routes.methods().forEach((verb, endpoint) ->
                LOG.log(Level.DEBUG, () -> verb + " " + path + " handled by " + endpoint.method() + " in domain " + endpoint.method().domain())));
    }

    public static Builder builder(GameRuntime runtime) { return new Builder(runtime); }

    @Override public void handle(HttpExchange exchange) {
        FullHttpRequest request = exchange.request();
        Path path = paths.get(exchange.path());
        if (path == null) {
            exchange.respond(HttpResponseStatus.NOT_FOUND);
            return;
        }
        Endpoint endpoint = path.methods().get(request.method().name());
        if (endpoint == null) {
            FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.METHOD_NOT_ALLOWED);
            response.headers().set(HttpHeaderNames.ALLOW, path.allow());
            exchange.respond(response);
            return;
        }
        Object argument;
        try {
            argument = endpoint.argument() == FullHttpRequest.class ? request
                    : Objects.requireNonNull(codec.decode(request, endpoint.argument()), "The codec read nothing");
        } catch (Exception unreadable) {
            badRequest(exchange, unreadable);
            return;
        }
        GameContext source = GameContext.of(0, 0);
        Route route;
        try {
            route = endpoint.method().route(source, argument);
        } catch (IllegalArgumentException invalid) {
            badRequest(exchange, invalid);
            return;
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Cannot route HTTP request " + request.uri(), e);
            exchange.respond(HttpResponseStatus.INTERNAL_SERVER_ERROR);
            return;
        }
        HttpRequestContext context = new HttpRequestContext(route, source.metadata(), exchange, codec);
        request.retain(); // the exchange releases its reference when this returns; the task keeps its own
        try {
            runtime.execute(context, new EndpointTask(endpoint.method(), argument, request));
        } catch (GameRuntimeException refused) {
            if (refused.getSuppressed().length != 0)
                LOG.log(Level.ERROR, "Failed to answer or release a refused HTTP request for " + endpoint.method(), refused);
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Cannot run HTTP request " + request.uri(), e);
            context.fail(RUNTIME_EXECUTION_ERROR);
        }
    }

    private static void badRequest(HttpExchange exchange, Exception cause) {
        if (LOG.isLoggable(Level.DEBUG)) LOG.log(Level.DEBUG, "Bad HTTP request " + exchange.request().uri() + ": " + cause);
        exchange.respond(HttpResponseStatus.BAD_REQUEST);
    }

    private record Path(Map<String, Endpoint> methods, String allow) {}

    /** An endpoint and the type of the argument it takes. */
    private record Endpoint(AnnotatedMethod method, Type argument) {}

    /** A request on its endpoint. It keeps a reference to the request, which goes back whether it runs or not. */
    private record EndpointTask(AnnotatedMethod method, Object argument, FullHttpRequest request) implements GameTask<HttpRequestContext> {
        @Override public void run(HttpRequestContext context) throws Exception {
            try {
                Object result = method.invoke(context, argument);
                if (result != null) context.reply(result);
                else if (!method.returnsVoid()) throw new IllegalStateException(method + " returned null; only a void endpoint answers later");
            } finally {
                request.release();
            }
        }

        @Override public void refused(HttpRequestContext context) { request.release(); }
    }

    public static final class Builder {
        private final GameRuntime runtime;
        private final Map<String, Map<String, Endpoint>> endpoints = new HashMap<>();
        private HttpCodec codec = HttpCodec.basic();

        private Builder(GameRuntime runtime) { this.runtime = Objects.requireNonNull(runtime, "runtime"); }

        /**
         * Registers every {@link HttpMethod} of each object. Two endpoints for one method and path, a path not
         * starting with a slash, a context other than HttpRequestContext or its supertypes, an unregistered domain,
         * or an invalid route key throws IllegalArgumentException. HTTP has no source business id, so each endpoint
         * needs a routeKey member on its argument or a fixed key on its Domain.
         * If registration fails, this call leaves earlier registrations unchanged and adds no endpoints.
         */
        public Builder register(Collection<?> targets) {
            Map<String, Map<String, Endpoint>> batch = new HashMap<>();
            for (Object target : targets) {
                for (AnnotatedMethod method : AnnotatedMethod.scan(runtime, target, HttpMethod.class, HttpMethod::routeKey)) {
                    method.requireContext(HttpRequestContext.class);
                    method.requireExplicitRouteKey();
                    HttpMethod mapping = method.method().getAnnotation(HttpMethod.class);
                    String path = mapping.value(), verb = mapping.method().toUpperCase(Locale.ROOT);
                    if (!path.startsWith("/")) throw new IllegalArgumentException(method + ": path must start with /");
                    Type[] parameters = method.method().getGenericParameterTypes();
                    Endpoint endpoint = new Endpoint(method, parameters[parameters.length - 1]);
                    Map<String, Endpoint> methods = batch.computeIfAbsent(path,
                            p -> new LinkedHashMap<>(endpoints.getOrDefault(p, Map.of())));
                    Endpoint existing = methods.putIfAbsent(verb, endpoint);
                    if (existing != null)
                        throw new IllegalArgumentException(verb + " " + path + " is handled by both " + existing.method() + " and " + method);
                }
            }
            endpoints.putAll(batch);
            return this;
        }

        /** How arguments are read and results and failures written; {@link HttpCodec#basic()} by default. */
        public Builder codec(HttpCodec codec) {
            this.codec = Objects.requireNonNull(codec, "codec");
            return this;
        }

        /** With the basic codec, an endpoint taking an argument it cannot read throws IllegalArgumentException. */
        public HttpRoutes build() {
            if (codec == BasicHttpCodec.INSTANCE)
                for (Map<String, Endpoint> methods : endpoints.values())
                    for (Endpoint endpoint : methods.values())
                        if (endpoint.argument() != FullHttpRequest.class && !BasicHttpCodec.decodes(endpoint.argument()))
                            throw new IllegalArgumentException(endpoint.method() + " takes " + endpoint.argument().getTypeName()
                                    + ", which the basic codec cannot read; configure an HttpCodec");
            return new HttpRoutes(this);
        }
    }
}
