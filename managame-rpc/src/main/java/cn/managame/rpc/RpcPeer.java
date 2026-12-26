package cn.managame.rpc;

import static cn.managame.FrameworkErrorCodes.RPC_OVERLOADED;
import static cn.managame.FrameworkErrorCodes.RPC_UNAVAILABLE;

import cn.managame.Metadata;
import cn.managame.network.connection.Connection;
import cn.managame.network.connection.WriteStatus;
import cn.managame.network.netty.NetworkClient;
import cn.managame.rpc.Refusal.Reason;
import cn.managame.rpc.RpcCodec.Handshake;
import io.netty.util.AttributeKey;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Another node, known by its id, one to one with the process running it, whichever side dialed: one this node
 * dials ({@link RpcNode#createPeer}) or one that dials this node and joins when its handshake completes. Either
 * way every connection carries calls, notifies and answers both ways.
 *
 * <pre>{@code
 * peer.call(RpcRequest.of(RANK_OF, playerId, body), (request, response) -> ...);
 * peer.notify(RpcNotify.of(MAIL_ARRIVED, playerId, body));
 * }</pre>
 *
 * <p>A peer has as many connections as the dialing side opens, each in a slot of its own. A call or notify goes on
 * the connection of the slot its route key hashes to (a key in the slot range selects it directly).
 * Messages with one key reach the peer in the order they
 * were sent; while that connection is down they go on the next connection up, and when none is up a call fails
 * with RPC_UNAVAILABLE. A peer without connections stays known until it is removed, and the node dialing in again
 * rejoins the same instance.
 *
 * <p>Each running instance of a node has its own {@link #incarnation()}, so a restart is told from a reconnect.
 * Only one instance of a peer is connected at a time: a newer one replaces the connected one, whose connections
 * close and whose waiting calls fail, and an older one is refused while a newer one is connected.
 *
 * <p>The calls waiting for an answer are the peer's, under request ids of the peer's own, not any connection's:
 * an answer ends its call on whichever connection of the instance it comes, so a call outlives the connection it
 * went out on while another is up. When the last one closes, as when the peer's process crashed or stopped, the
 * waiting calls fail at once. Their timeouts end them too, and so do a new instance of the peer, its removal and
 * the close of the node.
 *
 * <p>A message handed to {@link #call}, {@link #notify(RpcNotify)} or {@link #reply} becomes the node's, which
 * releases it once sent and also when it cannot be sent, so the caller must not use it afterwards; to pass on a
 * message received in the handler, retain it first.
 *
 * <p>Calls, notifies and answers take no lock: they read the instance connected and its connections from one
 * immutable {@link Instance}, and the waiting calls are lock-free. Only connections joining and leaving lock the
 * peer, and the handler hears them under that lock, so it hears one peer's changes in order and may still call or
 * notify any peer. The calls a new instance cannot answer fail under it too, before that instance has a connection,
 * so what the handler asks as it hears the new instance connect is asked of that one and waits for its answer.
 */
public final class RpcPeer {
    private static final System.Logger LOG = System.getLogger("cn.managame.rpc");
    private static final AttributeKey<RpcPeer> KEY = AttributeKey.valueOf("cn.managame.rpc.peer");
    /** Connections share a session only while at least one remains up. */
    private static final AttributeKey<Object> SESSION = AttributeKey.valueOf("cn.managame.rpc.session");
    private final RpcNode node;
    private final int nodeId;
    private final boolean outbound;
    private final PendingCalls pending;
    private final PeerMetrics meters;
    /** The dialers keeping the connections to an outbound peer up. */
    private volatile List<NetworkClient> clients = List.of();
    /** Replaced whole, under this, as connections join and leave. */
    private volatile Instance instance;
    private volatile Metadata metadata = Metadata.empty();
    private volatile boolean removed;

    /**
     * The running instance of the peer connected, 0 before the first, and its connection in each slot, null while
     * it is down; as many slots as the dialing side opens connections. Never changed once published.
     */
    private record Instance(long incarnation, Connection[] slots, Object session) {
        Instance(long incarnation, int count) { this(incarnation, new Connection[count], new Object()); }

        /** A replacement may have fewer slots, or a new connection in the same slot. */
        int slotOf(Connection connection) {
            int slot = connection.get(RpcConnectionHandler.SLOT);
            return slot < slots.length && slots[slot] == connection ? slot : -1;
        }
    }

    RpcPeer(RpcNode node, int nodeId, int dialedSlots, AtomicInteger requestIds) {
        this.node = node;
        this.nodeId = nodeId;
        outbound = dialedSlots != 0;
        pending = new PendingCalls(node.maxPendingCalls(), requestIds, this::failed);
        instance = new Instance(0, dialedSlots);
        meters = new PeerMetrics(node.metrics(), nodeId, pending::size, this::connectionCount, this::queuedBytes);
    }

    /** The bytes written to the peer's connections and not yet taken by their sockets; read when the backend collects. */
    private long queuedBytes() {
        long queued = 0;
        for (Connection connection : instance.slots()) if (connection != null) queued += RpcCodec.queuedBytes(connection);
        return queued;
    }

    PeerMetrics meters() { return meters; }

    public int nodeId() { return nodeId; }

    /**
     * The running instance of the node last connected, which a restart changes; 0 before the first handshake. Newer
     * instances have larger incarnations as long as the clocks of the machines they start on roughly agree.
     */
    public long incarnation() { return instance.incarnation(); }

    /** What the peer sent in its latest handshake: whatever its application put there. Empty before the first. */
    public Metadata metadata() { return metadata; }

    /** True when this node dials the peer, false when the peer dials this node. */
    public boolean isOutbound() { return outbound; }

    /** Whether at least one connection is up, so that calls and notifies can go out. */
    public boolean isConnected() { return connectionCount() > 0; }

    public int connectionCount() { return connectionCount(instance.slots()); }

    private static int connectionCount(Connection[] slots) {
        int up = 0;
        for (Connection connection : slots) if (connection != null) up++;
        return up;
    }

    /** The calls to the peer waiting for their answer. */
    public int pendingCount() { return pending.size(); }

    /** Removal and node shutdown stop traffic before the sockets close. */
    private boolean isClosed() { return removed || node.isClosed(); }

    /** {@link #call(RpcRequest, Duration, RpcCallback)} with the node's timeout. */
    public void call(RpcRequest request, RpcCallback callback) { call(request, node.timeout(), callback); }

    /**
     * Sends {@code request} under a new request id and a deadline {@code timeout} away, on the connection its route
     * key picks, and hands the outcome to {@code callback}, exactly once and never on the calling thread.
     * If the deadline passes before encoding, the request is released without sending it. An answer processed
     * at or after the deadline times out the call even if the time wheel has not yet run. A timeout cannot
     * recall a request already sent. Nothing
     * about the network throws: the callback receives the callee's answer, which may be a failure code of the
     * callee's, or one of
     * <ul>
     * <li>RPC_UNAVAILABLE: no connection is up, the peer's last connection closed while the call waited, a new
     * instance of the peer replaced the one asked, or the peer was removed or this node closed: try another node;</li>
     * <li>RPC_OVERLOADED: the connection is too busy to take the request, or as many calls as the builder's
     * {@code maxPendingCalls} wait already: the peer is there, and asking it more only makes it worse;</li>
     * <li>RPC_TIMEOUT: no answer within {@code timeout}, also when the request or its answer was lost with a
     * connection that closed while another stayed up;</li>
     * <li>RPC_PROTOCOL_ERROR: the answer was larger than the callee's largest frame.</li>
     * </ul>
     *
     * @throws IllegalArgumentException for a timeout under a millisecond, or a request larger than this node's
     *                                  largest frame, after releasing the request
     */
    public void call(RpcRequest request, Duration timeout, RpcCallback callback) {
        Objects.requireNonNull(request, "request");
        long timeoutNanos;
        try {
            Objects.requireNonNull(callback, "callback");
            if (timeout.toMillis() < 1) throw new IllegalArgumentException("timeout must be at least one millisecond");
            if (!RpcCodec.fits(request, node.maxFrameLength()))
                throw new IllegalArgumentException("Request " + request.command() + " is larger than the largest frame, " + node.maxFrameLength() + " bytes");
            timeoutNanos = timeout.toNanos();
        } catch (RuntimeException e) {
            request.release();
            throw e;
        }
        long start = System.nanoTime();
        Call call = new Call(pending, request, callback, start, start + timeoutNanos);
        Instance selected = instance;
        Connection connection = isClosed() ? null : connection(selected.slots(), request.routeKey());
        if (connection == null || !connection.isWritable() || !pending.add(call)) {
            call.release();
            failLater(call, connection == null ? RPC_UNAVAILABLE : RPC_OVERLOADED);
            return;
        }
        try {
            call.setTimeout(node.timer().newTimeout(call, timeoutNanos, TimeUnit.NANOSECONDS));
        } catch (IllegalStateException stopped) {} // the node is closing, and fails the call
        // A disconnect or replacement before pending.add could not have drained this call.
        WriteStatus status = isClosed() || selected.session() != instance.session()
                ? WriteStatus.INACTIVE : connection.write(call);
        if (status == WriteStatus.ACCEPTED) {
            meters.sent();
            return;
        }
        call.release();
        if (pending.remove(call)) failLater(call, status == WriteStatus.NOT_WRITABLE ? RPC_OVERLOADED : RPC_UNAVAILABLE);
    }

    /**
     * Sends {@code notify} on the connection its route key picks and returns what became of it, releasing it unless
     * ACCEPTED:
     * <ul>
     * <li>ACCEPTED: the connection took it, though it may still close before the notify leaves;</li>
     * <li>NOT_WRITABLE: the connection is too busy;</li>
     * <li>INACTIVE: no connection is up, the peer was removed, or this node closed.</li>
     * </ul>
     *
     * @throws IllegalArgumentException when the notify is larger than this node's largest frame, after releasing it
     */
    public WriteStatus notify(RpcNotify notify) {
        Objects.requireNonNull(notify, "notify");
        if (!RpcCodec.fits(notify, node.maxFrameLength())) {
            notify.release();
            throw new IllegalArgumentException("Notify " + notify.command() + " is larger than the largest frame, "
                    + node.maxFrameLength() + " bytes");
        }
        Connection connection = isClosed() ? null : connection(notify.routeKey());
        WriteStatus status = WriteStatus.INACTIVE;
        if (connection != null) status = RpcCodec.write(connection, notify);
        else notify.release();
        meters.notified(status);
        return status;
    }

    /** The connection of the slot {@code routeKey} hashes to or, while that is down, the next one up; null for none. */
    private Connection connection(long routeKey) { return connection(instance.slots(), routeKey); }

    private static Connection connection(Connection[] slots, long routeKey) {
        int count = slots.length;
        int home = routeSlot(routeKey, count);
        for (int i = 0; i < count; i++) {
            Connection connection = slots[home + i < count ? home + i : home + i - count];
            if (connection != null && connection.isActive()) return connection;
        }
        return null;
    }

    /** Fails {@code call} with {@code code} on an EventLoop its route key picks: never inside {@link #call}. */
    private void failLater(Call call, int code) { node.runOnEventLoop(call.request.routeKey(), () -> call.fail(code)); }

    /** Preserve explicit slot numbers. Other keys may have constant low bits, as in ids from one server. */
    static int routeSlot(long key, int count) {
        if (count < 2) return 0;
        if (key >= 0 && key < count) return (int) key;
        long hash = (key * 0x9e3779b97f4a7c15L) >>> 32;
        return (int) ((hash * count) >>> 32);
    }

    static RpcPeer of(Connection connection) { return connection.get(KEY); }

    boolean current(Connection connection) { return !isClosed() && instance.slotOf(connection) >= 0; }

    /**
     * Writes {@code response}, from any thread, to {@code connection}, the one its request came on, or, once that has
     * closed, to another connection of the same instance if the peer stayed connected throughout. After a full
     * disconnect an old answer is discarded even on reconnect. Once removal or node shutdown begins, a new
     * reply is released and returns INACTIVE. It writes even when the connection is busy because
     * the work behind the answer is done. Returns ACCEPTED, or INACTIVE, releasing
     * the answer, when that instance has no connection up, as while its only one is dialed again; the call failed
     * with RPC_UNAVAILABLE on the caller when that last connection closed. An answer larger than the largest frame
     * reaches the caller as RPC_PROTOCOL_ERROR instead.
     *
     * @throws NullPointerException if the connection is null, after releasing the response
     */
    public WriteStatus reply(Connection connection, RpcResponse response) {
        Objects.requireNonNull(response, "response");
        if (connection == null) {
            response.release();
            throw new NullPointerException("connection");
        }
        Instance current = instance;
        Connection target = null;
        if (!isClosed() && connection.get(SESSION) == current.session()) {
            target = current.slotOf(connection) >= 0 && connection.isActive()
                    ? connection : connection(current.slots(), response.requestId());
        }
        if (target == null) {
            response.release();
            meters.repliesLost.increment();
            return WriteStatus.INACTIVE;
        }
        boolean busy = meters.repliesBusy != null && !target.isWritable();
        WriteStatus status = RpcCodec.writeEvenIfBusy(target, response);
        if (status != WriteStatus.ACCEPTED) meters.repliesLost.increment();
        else if (busy) meters.repliesBusy.increment();
        return status;
    }

    /** An answer from the peer: it ends its call, if that still waits. */
    void answer(RpcResponse response) {
        Call call = pending.remove(response.requestId());
        if (call == null) {
            meters.unmatched.increment();
            return;
        }
        long now = System.nanoTime();
        if (now - call.deadline >= 0) {
            meters.unmatched.increment();
            call.timedOut();
            return;
        }
        meters.answered(now - call.start);
        if (!response.isSuccess()) failed(response.code());
        call.complete(response);
    }

    private void failed(int code) { meters.failed(code); }

    /** The connections the dialing side opens: fixed for a peer this node dials. */
    int slotCount() { return instance.slots().length; }

    void dial(List<NetworkClient> clients) { this.clients = clients; }

    /**
     * Adds a connection that completed its handshake with an instance of the peer, unless refused:
     * when the peer was removed or the node closed, an older instance dials while a newer one is connected, or the
     * connections of one instance disagree on their number. A newer instance than the one known replaces it: the
     * old one's connections close and its waiting calls fail, as it cannot answer them. The handshake reply must be
     * accepted before changing the connected instance. Returns why the connection was refused, or null.
     */
    Refusal addConnection(Connection connection, Handshake theirs) {
        Connection lingering;
        synchronized (this) {
            if (isClosed()) return new Refusal(Reason.CLOSED, "node " + nodeId + " was removed, or this node closed");
            Instance current = instance;
            Connection[] old = current.slots();
            boolean changed = theirs.incarnation() != current.incarnation();
            boolean connected = changed && connectionCount(old) > 0;
            if (connected && theirs.incarnation() < current.incarnation())
                return new Refusal(Reason.INSTANCE, "an older instance of node " + nodeId + " dials while a newer one is connected");
            if (!changed && !outbound && theirs.slots() != old.length)
                return new Refusal(Reason.INSTANCE, "node " + nodeId + " opens " + theirs.slots() + " connections, after " + old.length);
            int slot = theirs.slot();
            if (!outbound) {
                WriteStatus status = node.writeHandshake(connection, slot, theirs.slots());
                if (status != WriteStatus.ACCEPTED) return Refusal.write(status);
                connection.set(RpcConnectionHandler.SLOT, slot);
            }
            if (changed) {
                boolean replaced = current.incarnation() != 0;
                if (replaced) {
                    if (connected) LOG.log(Level.WARNING, "A new instance of node " + nodeId + " replaces the connected one");
                    meters.restarts.increment();
                }
                if (connected) {
                    // The departing instance is already offline, but still owns the disconnect event.
                    instance = new Instance(current.incarnation(), old.length);
                    node.fireDisconnected(this);
                }
                current = new Instance(theirs.incarnation(), theirs.slots());
                instance = current;
                // The old instance's connections and calls end here, while the new one has no connection yet: a call
                // made from now on, as by the handler hearing it connect, is the new instance's and stays.
                for (Connection up : old) if (up != null) up.close();
                if (replaced) pending.failAll(RPC_UNAVAILABLE);
            }
            metadata = theirs.metadata();
            connection.set(SESSION, current.session());
            connection.set(KEY, this);
            Connection[] slots = current.slots().clone();
            lingering = slots[slot]; // the slot dialed again while its old connection lingers
            slots[slot] = connection;
            instance = new Instance(current.incarnation(), slots, current.session());
            if (lingering == null && connectionCount(slots) == 1) node.fireConnected(this);
        }
        if (lingering != null) lingering.close();
        return null;
    }

    /**
     * Removes a connection that closed. The calls sent on it keep waiting while another connection is up, as their
     * answers may come on it; once none is, every waiting call fails with RPC_UNAVAILABLE.
     */
    void removeConnection(Connection connection) {
        List<Call> disconnected = List.of();
        synchronized (this) {
            Instance current = instance;
            int slot = current.slotOf(connection);
            if (slot < 0) return;
            meters.disconnects.increment();
            Connection[] slots = current.slots().clone();
            slots[slot] = null;
            boolean last = connectionCount(slots) == 0;
            instance = new Instance(current.incarnation(), slots, last ? new Object() : current.session());
            if (last) {
                // Detach this batch before another EventLoop can publish a new connection.
                disconnected = pending.drain();
                try {
                    node.fireDisconnected(this);
                } finally {
                    if (removed) notifyAll();
                }
            }
        }
        for (Call call : disconnected) call.fail(RPC_UNAVAILABLE);
    }

    /** Fails the waiting calls with RPC_UNAVAILABLE, then stops dialing and closes every connection. */
    boolean remove() {
        Connection[] slots;
        synchronized (this) {
            if (removed) return false;
            removed = true;
            slots = instance.slots();
        }
        close();
        for (Connection connection : slots) if (connection != null) connection.close();
        // The last disconnect clears its slot and runs the callback under this same lock.
        boolean interrupted = false;
        synchronized (this) {
            while (isConnected()) {
                try { wait(); }
                catch (InterruptedException e) { interrupted = true; }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        return true;
    }

    /** The node is closing: the waiting calls fail with RPC_UNAVAILABLE, dialing stops and the peer lets go of its gauges. */
    void close() {
        pending.failAll(RPC_UNAVAILABLE);
        for (NetworkClient client : clients) client.close();
        meters.close();
    }

    @Override public String toString() {
        return "RpcPeer[" + nodeId + (outbound ? ", dialed" : ", dialing in") + ", " + connectionCount() + " connections]";
    }
}
