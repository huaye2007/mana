package cn.managame.rpc;

import static cn.managame.FrameworkErrorCodes.RPC_TIMEOUT;

import io.netty.util.ReferenceCounted;
import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import java.lang.System.Logger.Level;

/**
 * One call: the message a connection encodes as a Request, under the id and deadline the call assigned, and the
 * entry its peer's {@link PendingCalls} keep until it ends. Its timeout on the node's time wheel fails it with
 * RPC_TIMEOUT. Reference-counted through the request's body, so that Netty releases the body of a call it could
 * not write.
 */
final class Call implements ReferenceCounted, TimerTask {
    private static final System.Logger LOG = System.getLogger("cn.managame.rpc");
    final PendingCalls calls;
    final RpcRequest request;
    final RpcCallback callback;
    /** When the call was made, on {@link System#nanoTime()}. */
    final long start;
    /** A {@link System#nanoTime()} value, never 0. */
    final long deadline;
    /** Assigned by {@link PendingCalls#add}, before the call joins them, which publishes it. */
    int id;
    private volatile Timeout timeout;

    Call(PendingCalls calls, RpcRequest request, RpcCallback callback, long start, long deadline) {
        this.calls = calls;
        this.request = request;
        this.callback = callback;
        this.start = start;
        this.deadline = deadline != 0 ? deadline : 1;
    }

    /** A disconnect may already have taken the call out and completed it before the timer returned. */
    void setTimeout(Timeout timeout) {
        this.timeout = timeout;
        if (!calls.contains(this)) timeout.cancel();
    }

    /** The time wheel: no answer in time. */
    @Override public void run(Timeout timeout) {
        if (calls.remove(this)) timedOut();
    }

    void timedOut() {
        LOG.log(Level.DEBUG, () -> this + " timed out");
        fail(RPC_TIMEOUT);
    }

    /** Ends the call with {@code response}, which the caller releases afterwards. */
    void complete(RpcResponse response) {
        Timeout pending = timeout;
        if (pending != null) pending.cancel();
        try {
            callback.onResponse(request.sentAs(id, deadline), response);
        } catch (Throwable cause) {
            LOG.log(Level.WARNING, "An RPC callback threw", cause);
        }
    }

    void fail(int code) {
        calls.failed.accept(code);
        complete(RpcResponse.failure(id, code));
    }

    @Override public int refCnt() { return request.refCnt(); }
    @Override public Call retain() { request.retain(); return this; }
    @Override public Call retain(int increment) { request.retain(increment); return this; }
    @Override public Call touch() { request.touch(); return this; }
    @Override public Call touch(Object hint) { request.touch(hint); return this; }
    @Override public boolean release() { return request.release(); }
    @Override public boolean release(int decrement) { return request.release(decrement); }

    @Override public String toString() { return "Call[" + id + ", command " + request.command() + "]"; }
}
