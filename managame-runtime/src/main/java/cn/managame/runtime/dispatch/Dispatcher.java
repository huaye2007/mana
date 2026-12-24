package cn.managame.runtime.dispatch;

import static cn.managame.FrameworkErrorCodes.HANDLER_NOT_FOUND;
import static cn.managame.FrameworkErrorCodes.INVALID_ROUTE_KEY;
import static cn.managame.FrameworkErrorCodes.RUNTIME_EXECUTION_ERROR;

import cn.managame.runtime.Context;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameRuntimeException;
import cn.managame.runtime.Route;
import cn.managame.runtime.annotation.AnnotatedMethod;
import cn.managame.runtime.annotation.HandleMethod;
import java.lang.System.Logger.Level;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Runs messages on their {@link HandleMethod} handlers, whatever protocol carried them, so one Dispatcher can serve
 * every entry of an application. Handlers are registered once, at startup, by passing the objects that declare
 * them:
 *
 * <pre>{@code
 * Dispatcher dispatcher = Dispatcher.builder(runtime).register(List.of(shop, guildSystem, login)).build();
 *
 * // In the application's own ConnectionHandler, which knows its packet format and whom its session acts for:
 * dispatcher.dispatch(GameContext.of(PLAYER, roleId, ROLE, roleId), packet.body(),
 *         result -> connection.write(new Packet(packet.seq(), result.code(), result.args(), result.data())));
 * }</pre>
 *
 * A message runs in its handler's domain, on the route key its handler's routeKey member holds, or else the domain's
 * resolver finds for it and the source, acting for the source's business identity, and its handler answers by
 * returning a {@link HandleResult}, or through its {@link HandleContext}, also later from any thread. Messages are
 * matched by exact class. One with no handler fails with HANDLER_NOT_FOUND, one that cannot be routed with
 * INVALID_ROUTE_KEY, one the runtime refuses with the runtime's code, and a handler that throws with
 * RUNTIME_EXECUTION_ERROR. The runtime's TaskInterceptors run around every handler, as around every task, and inside
 * them the Dispatcher's own {@link HandleInterceptor}s, which are given the handler's method and the message and so are
 * where a request is checked or a feature switched off.
 */
public final class Dispatcher {
    private static final System.Logger LOG = System.getLogger("cn.managame.runtime.dispatch");
    private final GameRuntime runtime;
    private final Map<Class<?>, AnnotatedMethod> handlers;
    private final HandleInterceptor[] interceptors;

    private Dispatcher(Builder b) {
        runtime = b.runtime;
        handlers = Map.copyOf(b.handlers);
        interceptors = b.interceptors.toArray(HandleInterceptor[]::new);
        LOG.log(Level.INFO, () -> "Dispatcher with " + handlers.size() + " handlers and " + interceptors.length + " interceptors");
        handlers.forEach((type, handler) -> LOG.log(Level.DEBUG, () -> type.getName() + " handled by " + handler + " in domain " + handler.domain()));
    }

    public static Builder builder(GameRuntime runtime) { return new Builder(runtime); }

    /** The runtime the handlers run on. */
    public GameRuntime runtime() { return runtime; }

    /** Dispatches a message that expects no answer. */
    public void dispatch(Context source, Object message) { dispatch(source, message, null); }

    /**
     * Dispatches {@code message} from {@code source}, the context it comes in with, which the application builds for
     * each message: who acts, such as the player a connection is logged in as, and the message's metadata; the
     * handler gives the domain, and its routeKey member or the domain's resolver the route key. {@code onAnswer}
     * delivers its answer in the application's format, a success and a failure alike, at most once, from whichever
     * thread answers, and holds the way back, such as the connection; it must not block, since that may be an
     * EventLoop. Null for a message that expects no answer. An IllegalArgumentException while routing answers
     * INVALID_ROUTE_KEY. Any other RuntimeException is logged and answers RUNTIME_EXECUTION_ERROR.
     */
    public void dispatch(Context source, Object message, Consumer<HandleResult> onAnswer) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(message, "message");
        AnnotatedMethod handler = handlers.get(message.getClass());
        if (handler == null) {
            reject(message, onAnswer, HANDLER_NOT_FOUND, "no handler");
            return;
        }
        Route route;
        try {
            route = handler.route(runtime, source, message);
        } catch (IllegalArgumentException e) {
            reject(message, onAnswer, INVALID_ROUTE_KEY, e);
            return;
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Cannot route message for " + handler, e);
            if (onAnswer != null) onAnswer.accept(HandleResult.fail(RUNTIME_EXECUTION_ERROR));
            return;
        }
        HandleContext context = new HandleContext(route, source.metadata(), onAnswer);
        try {
            runtime.execute(context, task -> {
                if (interceptors.length == 0) handle(handler, task, message);
                else intercept(handler, task, message);
            });
        } catch (GameRuntimeException refused) {
            // execute answered the request with the refusal's code
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "Cannot run " + handler, e);
            context.fail(RUNTIME_EXECUTION_ERROR);
        }
    }

    /** The handler, and the answer it returned; only a void handler answers later. */
    private static void handle(AnnotatedMethod handler, HandleContext context, Object message) throws Exception {
        Object result = handler.invoke(context, message);
        if (result != null) context.answer((HandleResult) result);
        else if (!handler.returnsVoid()) throw new IllegalStateException(handler + " returned null; only a void handler answers later");
    }

    /**
     * The befores in order, the handler unless one refused the message, then the after of each before that returned
     * true, in reverse. All of them run whatever one throws, and what was thrown goes on to the runtime.
     */
    private void intercept(AnnotatedMethod handler, HandleContext context, Object message) throws Exception {
        Method method = handler.method();
        int entered = 0;
        Throwable failure = null;
        try {
            while (entered < interceptors.length && interceptors[entered].before(context, method, message)) entered++;
            if (entered == interceptors.length) {
                handle(handler, context, message);
            } else {
                LOG.log(Level.DEBUG, () -> "An interceptor refused " + message.getClass().getName() + " for " + handler);
                context.fail(RUNTIME_EXECUTION_ERROR); // does nothing if the interceptor answered, as it should
            }
        } catch (Exception | Error e) {
            failure = e;
        }
        Throwable thrown = failure;
        for (int i = entered - 1; i >= 0; i--) {
            try {
                interceptors[i].after(context, method, message, failure);
            } catch (Exception | Error e) {
                if (thrown == null) thrown = e;
                else if (thrown != e) thrown.addSuppressed(e);
            }
        }
        if (thrown instanceof Error error) throw error;
        if (thrown != null) throw (Exception) thrown;
    }

    private static void reject(Object message, Consumer<HandleResult> onAnswer, int errorCode, Object reason) {
        if (LOG.isLoggable(Level.DEBUG)) LOG.log(Level.DEBUG, "Rejected " + message.getClass().getName() + ": " + reason);
        if (onAnswer != null) onAnswer.accept(HandleResult.fail(errorCode));
    }

    public static final class Builder {
        private final GameRuntime runtime;
        private final Map<Class<?>, AnnotatedMethod> handlers = new HashMap<>();
        private final List<HandleInterceptor> interceptors = new ArrayList<>();

        private Builder(GameRuntime runtime) { this.runtime = Objects.requireNonNull(runtime, "runtime"); }

        /**
         * Adds interceptors around every handler, each given the handler's method and the message; their before
         * methods run in the order they were added. See {@link HandleInterceptor}.
         */
        public Builder intercept(Collection<? extends HandleInterceptor> interceptors) {
            for (HandleInterceptor interceptor : interceptors) this.interceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
            return this;
        }

        /**
         * Registers every {@link HandleMethod} of each object. A primitive message parameter, duplicate message
         * class, return type other than HandleResult or void, incompatible context, unregistered domain or
         * missing routeKey member throws IllegalArgumentException.
         */
        public Builder register(Collection<?> targets) {
            for (Object target : targets) {
                for (AnnotatedMethod handler : AnnotatedMethod.scan(runtime, target, HandleMethod.class, HandleMethod::routeKey)) {
                    if (handler.messageType().isPrimitive())
                        throw new IllegalArgumentException(handler + " must take a reference type as its message");
                    Class<?> returned = handler.method().getReturnType();
                    if (returned != HandleResult.class && returned != void.class)
                        throw new IllegalArgumentException(handler + " must return HandleResult, or void to answer through its HandleContext");
                    handler.requireContext(HandleContext.class);
                    AnnotatedMethod existing = handlers.putIfAbsent(handler.messageType(), handler);
                    if (existing != null)
                        throw new IllegalArgumentException(handler.messageType().getName() + " is handled by both " + existing + " and " + handler);
                }
            }
            return this;
        }

        public Dispatcher build() { return new Dispatcher(this); }
    }
}
