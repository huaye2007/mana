package cn.managame.rpc;

import cn.managame.network.connection.WriteStatus;

/** Why a connection was refused: the words for the log, and the reason operators count it under. */
record Refusal(Reason reason, String text) {
    static Refusal write(WriteStatus status) { return new Refusal(Reason.WRITE, "handshake write refused: " + status); }

    enum Reason {
        /** Frames out of order, or a handshake that contradicts itself. */
        PROTOCOL,
        /** The two nodes speak different protocol versions. */
        VERSION,
        /** The wrong node answered, a node claims this one's id, or two nodes dial each other. */
        IDENTITY,
        /** The {@link RpcAuthenticator} said no. */
        ADMISSION,
        /** An older instance dials while a newer one is connected, or one instance disagrees on its connections. */
        INSTANCE,
        /** The connection could not accept the local handshake. */
        WRITE,
        /** The peer was removed, or this node closed. */
        CLOSED
    }
}
