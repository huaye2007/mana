package cn.managame.network.netty;

import io.netty.bootstrap.Bootstrap;
import io.netty.util.AttributeKey;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/** Starts clients on shared EventLoops. Public for use across packages only, not API. */
public final class ClientBatch {
    private ClientBatch() {}

    /** The batch owns the bootstrap. Each client takes its own snapshot before the next index is set. */
    public static List<NetworkClient> connect(Bootstrap bootstrap, SocketAddress remote, Duration minRetry, Duration maxRetry,
                                              AttributeKey<Integer> index, int count) {
        if (bootstrap.config().group() == null) throw new IllegalArgumentException("Shared EventLoops required");
        List<NetworkClient> clients = new ArrayList<>(count);
        try {
            for (int i = 0; i < count; i++)
                clients.add(NetworkClient.connect(bootstrap.attr(index, i), remote, minRetry, maxRetry));
            return List.copyOf(clients);
        } catch (RuntimeException | Error failure) {
            for (NetworkClient client : clients) {
                try { client.stop(); }
                catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
            }
            throw failure;
        }
    }
}
