package cn.managame.network.netty;

import io.netty.bootstrap.Bootstrap;
import io.netty.bootstrap.BootstrapConfig;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoop;
import io.netty.channel.EventLoopGroup;
import java.lang.System.Logger.Level;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * A connection to one remote address that stays up: the client connects at once, and whenever connecting fails
 * or the connection closes it tries again. The base delay doubles up to the maximum, with up to 20% jitter
 * within the configured bounds. The base starts from the minimum
 * again once a connection has stayed up for that maximum, so a server that accepts and closes at once, as one
 * refusing a handshake does, is not dialed at the shortest wait for ever. What each connection does is its handler,
 * normally a {@link ConnectionInitializer}, whose ConnectionHandler sees every connection come and go:
 *
 * <pre>{@code
 * NetworkClient client = NetworkClient.connect(new InetSocketAddress("10.0.0.2", 7001), initializer);
 * }</pre>
 *
 * Each client uses one EventLoop for registration and retries. {@link #close} cancels retries and closes
 * the current channel even if the connection is still being established.
 */
public final class NetworkClient implements AutoCloseable {
    private static final System.Logger LOG = System.getLogger("cn.managame.network");
    public static final Duration DEFAULT_MIN_RETRY = Duration.ofMillis(100);
    public static final Duration DEFAULT_MAX_RETRY = Duration.ofSeconds(10);
    private final Bootstrap bootstrap;
    private final SocketAddress remote;
    private final EventLoopGroup ownedGroup;
    private final EventLoop loop;
    private final long minRetryNanos, maxRetryNanos;
    private long retryNanos;
    private volatile ChannelFuture attempt;
    private ScheduledFuture<?> retry;
    private volatile boolean closed;

    private NetworkClient(Bootstrap bootstrap, SocketAddress remote, EventLoopGroup ownedGroup,
                          Duration minRetry, Duration maxRetry) {
        // Choose once. Taking a second turn for registration would skip every other worker.
        EventLoopGroup group = ownedGroup != null ? ownedGroup : bootstrap.config().group();
        loop = group.next();
        this.bootstrap = bootstrap.clone(loop);
        BootstrapConfig config = this.bootstrap.config();
        if (config.channelFactory() == null) this.bootstrap.channelFactory(NetworkTransports.socketChannelFactory(group));
        if (!config.options().containsKey(ChannelOption.TCP_NODELAY)) this.bootstrap.option(ChannelOption.TCP_NODELAY, true);
        this.remote = remote;
        this.ownedGroup = ownedGroup;
        minRetryNanos = minRetry.toNanos();
        maxRetryNanos = maxRetry.toNanos();
        retryNanos = minRetryNanos;
    }

    /** Connects with defaults for everything; see {@link #connect(Bootstrap, SocketAddress, Duration, Duration)}. */
    public static NetworkClient connect(SocketAddress remote, ChannelHandler handler) {
        return connect(new Bootstrap().handler(Objects.requireNonNull(handler, "handler")), remote);
    }

    public static NetworkClient connect(Bootstrap bootstrap, SocketAddress remote) {
        return connect(bootstrap, remote, DEFAULT_MIN_RETRY, DEFAULT_MAX_RETRY);
    }

    /**
     * Connects with the application's bootstrap, which must set the handler. What it leaves unset is filled in
     * on a copy, as {@link NetworkServer} does: an EventLoop of the client's own, shut down on close; the channel
     * type matching the EventLoops; TCP_NODELAY.
     */
    public static NetworkClient connect(Bootstrap bootstrap, SocketAddress remote, Duration minRetry, Duration maxRetry) {
        Objects.requireNonNull(remote, "remote");
        if (minRetry.toMillis() < 1 || maxRetry.compareTo(minRetry) < 0)
            throw new IllegalArgumentException("Retry delays must be at least one millisecond, the maximum no less than the minimum");
        BootstrapConfig config = bootstrap.config();
        if (config.handler() == null) throw new IllegalArgumentException("The bootstrap needs a handler");
        EventLoopGroup owned = config.group() == null ? NetworkTransports.newEventLoopGroup(1, "network-client") : null;
        try {
            NetworkClient client = new NetworkClient(bootstrap, remote, owned, minRetry, maxRetry);
            client.loop.execute(client::connectNow);
            return client;
        } catch (RuntimeException | Error failure) {
            if (owned != null) owned.shutdownGracefully(0, 5, TimeUnit.SECONDS);
            throw failure;
        }
    }

    private synchronized void connectNow() {
        if (closed) return;
        retry = null;
        attempt = bootstrap.connect(remote);
        attempt.addListener((ChannelFuture connected) -> {
            if (closed) return;
            if (!connected.isSuccess()) {
                LOG.log(Level.DEBUG, () -> "Cannot connect to " + remote + ": " + connected.cause());
                retryLater();
                return;
            }
            Channel current = connected.channel();
            long connectedAt = System.nanoTime();
            LOG.log(Level.INFO, () -> "Connected to " + remote);
            current.closeFuture().addListener(gone -> {
                if (!closed) LOG.log(Level.INFO, () -> "Connection to " + remote + " closed; connecting again");
                if (System.nanoTime() - connectedAt >= maxRetryNanos) retryNanos = minRetryNanos;
                retryLater();
            });
        });
    }

    private synchronized void retryLater() {
        if (closed) return;
        long delay = retryDelay(retryNanos, minRetryNanos, maxRetryNanos);
        retryNanos += Math.min(retryNanos, maxRetryNanos - retryNanos);
        LOG.log(Level.DEBUG, () -> "Retrying " + remote + " in " + TimeUnit.NANOSECONDS.toMillis(delay) + " ms");
        retry = loop.schedule(this::connectNow, delay, TimeUnit.NANOSECONDS);
    }

    static long retryDelay(long base, long min, long max) {
        long low = Math.max(min, base - base / 5);
        long high = base + Math.min(base / 5, max - base);
        return low == high ? low : ThreadLocalRandom.current().nextLong(low, high);
    }

    public boolean isConnected() {
        ChannelFuture current = attempt;
        return current != null && current.isSuccess() && current.channel().isActive();
    }

    public SocketAddress remoteAddress() { return remote; }

    /** Also used to roll back a group of dials without waiting on another EventLoop. */
    ChannelFuture stop() {
        ChannelFuture current;
        synchronized (this) {
            closed = true;
            if (retry != null) retry.cancel(false);
            current = attempt;
        }
        if (current == null) return null;
        if (!current.isDone()) current.cancel(false);
        return current.channel().close();
    }

    /**
     * Stops queued attempts and closes even a connecting channel. On this client's EventLoop, including
     * one supplied by the application, throws IllegalStateException before stopping the client.
     */
    @Override public void close() {
        if (loop.inEventLoop()) throw new IllegalStateException("Cannot close a client on its own EventLoop");
        try {
            ChannelFuture closing = stop();
            if (closing != null) closing.awaitUninterruptibly();
        } finally {
            if (ownedGroup != null) ownedGroup.shutdownGracefully(0, 5, TimeUnit.SECONDS).awaitUninterruptibly();
        }
    }

    @Override public String toString() { return "NetworkClient[" + remote + "]"; }
}
