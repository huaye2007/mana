package cn.managame.runtime.executor;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/** The built-in RouteExecutors. Use a new instance per domain. */
public final class RouteExecutors {
    public static final int DEFAULT_MAX_PENDING_PER_KEY = 4096;
    public static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofSeconds(60);
    /** No key limit. Idle routes still expire. */
    public static final int DEFAULT_MAX_KEYS = Integer.MAX_VALUE;
    public static final int DEFAULT_MAX_PENDING_PER_THREAD = 65536;
    private static final AtomicInteger INSTANCES = new AtomicInteger();

    private RouteExecutors() {}

    /**
     * Each busy key runs on its own virtual thread. The first task runs directly and a waiting queue is
     * allocated only if more tasks arrive. Up to {@link #DEFAULT_MAX_PENDING_PER_KEY} tasks can wait per key.
     * The number of keys is unrestricted. Idle keys expire after {@link #DEFAULT_IDLE_TIMEOUT}.
     */
    public static RouteExecutor virtualThreads() {
        return virtualThreads(DEFAULT_MAX_PENDING_PER_KEY, DEFAULT_IDLE_TIMEOUT, DEFAULT_MAX_KEYS);
    }

    /** {@link #virtualThreads(int, Duration, int)} without a limit on the number of keys. */
    public static RouteExecutor virtualThreads(int maxPendingPerKey, Duration idleTimeout) {
        return virtualThreads(maxPendingPerKey, idleTimeout, DEFAULT_MAX_KEYS);
    }

    /**
     * @param maxPendingPerKey tasks one key may have waiting besides the running one; more are refused
     * @param idleTimeout how long a key must stay idle after its last task finishes before a sweep can remove it
     * @param maxKeys maximum cached keys, including idle ones. At capacity only new keys are refused.
     *                Use {@link #DEFAULT_MAX_KEYS} for no limit. Handed-on work bypasses both limits.
     */
    public static RouteExecutor virtualThreads(int maxPendingPerKey, Duration idleTimeout, int maxKeys) {
        if (idleTimeout.toMillis() <= 0) throw new IllegalArgumentException("idleTimeout must be at least one millisecond");
        return new KeyedRouteExecutor("game-route-" + INSTANCES.incrementAndGet(), positive(maxPendingPerKey, "maxPendingPerKey"), idleTimeout,
                positive(maxKeys, "maxKeys"));
    }

    /**
     * {@code threads} platform threads, a key always on the same thread. No state per key, but
     * a blocking task holds up every key on its thread. A thread with
     * {@link #DEFAULT_MAX_PENDING_PER_THREAD} tasks waiting refuses more.
     */
    public static RouteExecutor striped(int threads) { return striped(threads, DEFAULT_MAX_PENDING_PER_THREAD); }

    public static RouteExecutor striped(int threads, int maxPendingPerThread) {
        return new StripedRouteExecutor("game-striped-" + INSTANCES.incrementAndGet(), positive(threads, "threads"),
                positive(maxPendingPerThread, "maxPendingPerThread"));
    }

    private static int positive(int value, String name) {
        if (value <= 0) throw new IllegalArgumentException(name + " must be positive");
        return value;
    }
}
