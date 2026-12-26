package cn.managame.rpc;

import static cn.managame.FrameworkErrorCodes.RPC_HANDLER_ERROR;

import cn.managame.network.connection.Connection;
import cn.managame.network.connection.ConnectionHandler;
import cn.managame.network.connection.WriteStatus;
import cn.managame.rpc.Refusal.Reason;
import cn.managame.rpc.RpcCodec.Handshake;
import cn.managame.rpc.RpcCodec.Heartbeat;
import io.netty.util.AttributeKey;
import java.io.IOException;
import java.lang.System.Logger.Level;

/**
 * What every connection of a node does with its frames, shared by all of them: the handshake that joins it to a
 * peer, then answers to the peer's calls, the peer's requests and notifies to the application's handler, and the
 * dialing side's heartbeats, which the accepting side answers. Received frames are released by network after each
 * call returns.
 */
final class RpcConnectionHandler implements ConnectionHandler {
    /** The peer a connection was dialed to; unset on connections peers dial in. */
    static final AttributeKey<RpcPeer> DIALED = AttributeKey.valueOf("cn.managame.rpc.dialed");
    /** Set on the bootstrap when dialing, or by the handshake on an accepted connection. */
    static final AttributeKey<Integer> SLOT = AttributeKey.valueOf("cn.managame.rpc.slot");
    private static final System.Logger LOG = System.getLogger("cn.managame.rpc");
    private final RpcNode node;
    private final RpcHandler handler;
    private final RpcAuthenticator authenticator;

    /** {@code authenticator} may be null to admit every node. */
    RpcConnectionHandler(RpcNode node, RpcHandler handler, RpcAuthenticator authenticator) {
        this.node = node;
        this.handler = handler;
        this.authenticator = authenticator;
    }

    /** The dialing side speaks first, naming its slot and its connections. */
    @Override public void onActive(Connection connection) {
        if (connection.get(DIALED) instanceof RpcPeer dialed) {
            if (!node.isDialing(dialed)) {
                connection.close();
                return;
            }
            WriteStatus status = node.writeHandshake(connection, connection.get(SLOT), dialed.slotCount());
            if (status != WriteStatus.ACCEPTED) refuse(connection, Refusal.write(status));
        }
    }

    @Override public void onRead(Connection connection, Object frame) {
        RpcPeer peer = RpcPeer.of(connection);
        if (frame instanceof Handshake theirs) {
            Refusal refusal = handshake(connection, peer, theirs);
            if (refusal != null) refuse(connection, refusal);
        } else if (peer == null) {
            refuse(connection, new Refusal(Reason.PROTOCOL, "a frame came before the handshake"));
        } else if (peer.current(connection)) {
            switch (frame) {
                case RpcResponse response -> peer.answer(response);
                case RpcRequest request -> {
                    peer.meters().requestsReceived.increment();
                    dispatch(peer, connection, request);
                }
                case RpcNotify notify -> {
                    peer.meters().notifiesReceived.increment();
                    dispatch(peer, connection, notify);
                }
                case Heartbeat heartbeat -> {
                    if (connection.get(DIALED) == null) RpcCodec.writeEvenIfBusy(connection, Heartbeat.INSTANCE);
                }
                default -> {}
            }
        }
    }

    /**
     * The other side named itself. Both must speak the same protocol version, and the authenticator must admit it.
     * The dialed node must be the one this node meant to reach. A node dialing in must not be this node or one this
     * node dials itself, since two nodes must not dial each other, and must name a slot among its connections; it is
     * answered once accepted and before it joins, so this node's handshake precedes anything sent once it has
     * joined. Returns the reason for refusal, or null on success.
     */
    private Refusal handshake(Connection connection, RpcPeer joined, Handshake theirs) {
        if (joined != null) return new Refusal(Reason.PROTOCOL, "a second handshake");
        int id = theirs.nodeId();
        if (theirs.version() != RpcCodec.VERSION)
            return new Refusal(Reason.VERSION, "node " + id + " speaks protocol version " + theirs.version() + ", this node " + RpcCodec.VERSION);

        RpcPeer dialed = connection.get(DIALED);
        if (dialed == null) {
            if (id == node.nodeId()) return new Refusal(Reason.IDENTITY, "the other side claims this node's id " + id);
            if (theirs.slot() >= theirs.slots())
                return new Refusal(Reason.PROTOCOL, "node " + id + " names slot " + theirs.slot() + " of " + theirs.slots());
        } else {
            if (id != dialed.nodeId())
                return new Refusal(Reason.IDENTITY, "node " + id + " answered instead of node " + dialed.nodeId());
            int slot = connection.get(SLOT), slots = dialed.slotCount();
            if (theirs.slot() != slot || theirs.slots() != slots)
                return new Refusal(Reason.PROTOCOL, "node " + id + " answered with slot " + theirs.slot() + " of "
                        + theirs.slots() + ", expected " + slot + " of " + slots);
        }
        if (node.isClosed()) return new Refusal(Reason.CLOSED, "this node is closed");
        if (!authenticate(connection, theirs)) return new Refusal(Reason.ADMISSION, "node " + id + " was not admitted");
        if (dialed != null) return dialed.addConnection(connection, theirs);

        RpcPeer peer = node.peer(id);
        if (peer == null) {
            // Avoid registering a new peer and its meters on an already unwritable channel.
            if (!connection.isActive()) return Refusal.write(WriteStatus.INACTIVE);
            if (!connection.isWritable()) return Refusal.write(WriteStatus.NOT_WRITABLE);
            peer = node.inboundPeer(id);
            if (peer == null) return new Refusal(Reason.CLOSED, "this node is closed");
        }
        if (peer.isOutbound())
            return new Refusal(Reason.IDENTITY, "node " + id + " dials in, but this node dials it; only one of two nodes may dial the other");
        return peer.addConnection(connection, theirs);
    }

    private boolean authenticate(Connection connection, Handshake theirs) {
        if (authenticator == null) return true;
        try {
            return authenticator.authenticate(connection, theirs.nodeId(), theirs.metadata());
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "The RPC authenticator failed on node " + theirs.nodeId(), e);
            return false;
        }
    }

    private void dispatch(RpcPeer peer, Connection connection, Object msg) {
        try {
            handler.handleMessage(peer, connection, msg);
        } catch (RuntimeException e) {
            LOG.log(Level.ERROR, "The RPC handler failed on " + msg + " from node " + peer.nodeId(), e);
            peer.meters().handlerFailed.increment();
            if (msg instanceof RpcRequest request) peer.reply(connection, RpcResponse.failure(request.requestId(), RPC_HANDLER_ERROR));
        }
    }

    /** The connection leaves its peer. */
    @Override public void onInActive(Connection connection) {
        RpcPeer peer = RpcPeer.of(connection);
        if (peer != null) peer.removeConnection(connection);
    }

    @Override public void onException(Connection connection, Throwable cause) {
        if (cause instanceof IOException) {
            if (LOG.isLoggable(Level.DEBUG)) LOG.log(Level.DEBUG, "RPC connection failed; " + connection + "; " + cause);
        } else {
            LOG.log(Level.WARNING, "Closing RPC connection " + connection, cause);
        }
        connection.close();
    }

    private void refuse(Connection connection, Refusal refusal) {
        node.meters().refused(refusal.reason());
        LOG.log(Level.WARNING, "Closing RPC connection " + connection + ": " + refusal.text());
        connection.close();
    }
}
