package cn.managame.runtime.dispatch;

import cn.managame.Metadata;
import cn.managame.MetadataKey;
import cn.managame.runtime.RequestContext;
import cn.managame.runtime.Route;
import cn.managame.runtime.TaskKind;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.function.Consumer;

/**
 * The context of a dispatched message. It runs on the handler's route, acts for the source's business identity
 * with its metadata, and answers through what the application passed to {@link Dispatcher#dispatch}: the
 * application, not the framework, knows its packet format, and its callback holds the way back, such as the
 * connection and the packet's sequence number. A handler answers by returning a {@link HandleResult}, or through
 * {@code reply} and {@code fail}, also later from any thread. A message dispatched without a way to answer expects
 * none, and reply and fail then return false.
 */
public final class HandleContext implements RequestContext {
    private static final VarHandle ON_ANSWER;
    static {
        try {
            ON_ANSWER = MethodHandles.lookup().findVarHandle(HandleContext.class, "onAnswer", Consumer.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final Route route;
    /** Not volatile, so that making a context for each message costs no barrier; see {@link cn.managame.runtime.Context#put}. */
    private Metadata metadata;
    private Consumer<HandleResult> onAnswer;
    private final TaskKind kind;

    HandleContext(Route route, Metadata metadata, Consumer<HandleResult> onAnswer, TaskKind kind) {
        this.route = route;
        this.metadata = metadata;
        this.onAnswer = onAnswer;
        this.kind = kind;
    }

    @Override public TaskKind taskKind() { return kind; }

    @Override public int domain() { return route.domain(); }
    @Override public long routeKey() { return route.routeKey(); }
    @Override public byte businessType() { return route.businessType(); }
    @Override public long businessId() { return route.businessId(); }
    @Override public Metadata metadata() { return metadata; }

    /** In this message's context only: the source it was dispatched with keeps its metadata. */
    @Override public <T> void put(MetadataKey<T> key, T value) { metadata = metadata.with(key, value); }

    @Override public boolean reply(Object result) { return answer(HandleResult.ok(result)); }

    @Override public boolean fail(int errorCode) { return fail(errorCode, HandleResult.NO_ARGS); }

    /** {@code args} reach the application's callback as they are, in the {@link HandleResult}. */
    @Override public boolean fail(int errorCode, String... args) { return answer(HandleResult.fail(errorCode, args)); }

    /** Answers with {@code result}; false when the message expects no answer or was already answered. */
    @SuppressWarnings("unchecked") // only the constructor supplies a callback
    boolean answer(HandleResult result) {
        Consumer<HandleResult> callback = (Consumer<HandleResult>) ON_ANSWER.getAndSet(this, null);
        if (callback == null) return false;
        kind.answered(result.code());
        callback.accept(result);
        return true;
    }
}
