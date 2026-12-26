package cn.managame.runtime.http;

import static cn.managame.FrameworkErrorCodes.RUNTIME_EXECUTION_ERROR;

import cn.managame.FrameworkErrorCodes;
import cn.managame.Metadata;
import cn.managame.MetadataKey;
import cn.managame.network.http.HttpExchange;
import cn.managame.runtime.Context;
import cn.managame.runtime.RequestContext;
import cn.managame.runtime.Route;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpStatusClass;
import io.netty.util.ReferenceCountUtil;
import java.lang.System.Logger.Level;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.SocketAddress;
import java.util.Objects;

/**
 * The context of an HTTP request: answers go out as HTTP responses through the routes' codec. An endpoint rarely
 * needs it; when it does, it takes it as its first parameter or reads {@link #current()}.
 */
public final class HttpRequestContext implements RequestContext {
    private static final System.Logger LOG = System.getLogger("cn.managame.runtime.http");
    private static final String[] NO_ARGS = {};
    private static final VarHandle CODEC;
    static {
        try {
            CODEC = MethodHandles.lookup().findVarHandle(HttpRequestContext.class, "codec", HttpCodec.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final Route route;
    private Metadata metadata;
    private final HttpExchange exchange;
    /** The first reply takes the codec before encoding. A later failure then costs no encoding or response. */
    private HttpCodec codec;

    HttpRequestContext(Route route, Metadata metadata, HttpExchange exchange, HttpCodec codec) {
        this.route = route;
        this.metadata = metadata;
        this.exchange = exchange;
        this.codec = codec;
    }

    /** The context of the HTTP endpoint running on this thread; IllegalStateException in any other task or outside one. */
    public static HttpRequestContext current() {
        if (Context.current() instanceof HttpRequestContext context) return context;
        throw new IllegalStateException("The running task is not an HTTP request");
    }

    @Override public int domain() { return route.domain(); }
    @Override public long routeKey() { return route.routeKey(); }
    @Override public byte businessType() { return route.businessType(); }
    @Override public long businessId() { return route.businessId(); }
    @Override public Metadata metadata() { return metadata; }

    @Override public <T> void put(MetadataKey<T> key, T value) { metadata = metadata.with(key, value); }

    /** The request, for its headers or query; readable until the endpoint returns. */
    public FullHttpRequest request() { return exchange.request(); }

    /** The requesting peer, for example to restrict an endpoint to known addresses. */
    public SocketAddress remoteAddress() { return exchange.remoteAddress(); }

    /**
     * A FullHttpResponse is sent as is, and null, a success with nothing to send back, is an empty 200; anything else
     * goes through the codec, and a result it cannot encode is answered with the failure for RUNTIME_EXECUTION_ERROR,
     * and logged. Only the first answer is encoded. A duplicate returns false and releases any reference-counted
     * response or payload handed to it.
     */
    @Override public boolean reply(Object result) {
        HttpCodec encoder = (HttpCodec) CODEC.getAndSet(this, null);
        if (encoder == null) {
            while (result instanceof HttpResult wrapped) result = wrapped.data();
            ReferenceCountUtil.release(result);
            return false;
        }
        if (result == null) return exchange.respond(HttpResponseStatus.OK);
        FullHttpResponse response;
        try {
            response = finalResponse(result instanceof FullHttpResponse ready ? ready : encoder.encode(result));
        } catch (Throwable cause) {
            LOG.log(Level.ERROR, "Cannot encode the HTTP result " + result.getClass().getName(), cause);
            return sendFailure(encoder, RUNTIME_EXECUTION_ERROR, NO_ARGS);
        }
        return exchange.respond(response);
    }

    @Override public boolean fail(int errorCode) { return fail(errorCode, NO_ARGS); }

    /**
     * {@code args} reach {@link HttpCodec#encodeFailure} as they are, for it to make the failure's text from. A failure
     * it cannot encode is answered 500 with no body, and logged.
     */
    @Override public boolean fail(int errorCode, String... args) {
        Objects.requireNonNull(args, "args");
        HttpCodec encoder = (HttpCodec) CODEC.getAndSet(this, null);
        return encoder != null && sendFailure(encoder, errorCode, args);
    }

    private boolean sendFailure(HttpCodec encoder, int errorCode, String[] args) {
        FullHttpResponse response;
        try {
            response = finalResponse(encoder.encodeFailure(errorCode, args));
        } catch (Throwable cause) {
            LOG.log(Level.ERROR, "Cannot encode the HTTP failure " + FrameworkErrorCodes.describe(errorCode), cause);
            return exchange.respond(HttpResponseStatus.INTERNAL_SERVER_ERROR);
        }
        return exchange.respond(response);
    }

    private static FullHttpResponse finalResponse(FullHttpResponse response) {
        Objects.requireNonNull(response, "The HTTP codec returned null");
        HttpResponseStatus status = response.status();
        if (status.codeClass() == HttpStatusClass.INFORMATIONAL) {
            response.release();
            throw new IllegalArgumentException("A final HTTP response is required, got " + status);
        }
        return response;
    }
}
