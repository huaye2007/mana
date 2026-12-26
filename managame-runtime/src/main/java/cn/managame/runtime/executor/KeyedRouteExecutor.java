package cn.managame.runtime.executor;

import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_CLOSED;
import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_OVERLOADED;

import cn.managame.runtime.GameRuntimeException;
import java.lang.System.Logger.Level;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.time.Duration;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * One cached entry per recently used key. A virtual thread runs the first task directly, then drains any
 * tasks that arrived while the key was busy. The sweeper and producers compete for an idle entry by CAS.
 * Only executors with a key limit serialize the creation of new entries.
 */
final class KeyedRouteExecutor implements RouteExecutor {
    /** A long-busy key yields this often, since virtual threads are not time-sliced. */
    private static final int YIELD_EVERY = 64;
    /** The count of a retired queue, idle too long or drained after shutdown, which takes no more tasks. */
    private static final int RETIRED = -1;
    private static final System.Logger LOG = System.getLogger("cn.managame.runtime");
    private final ConcurrentHashMap<Long, KeyQueue> queues = new ConcurrentHashMap<>();
    private final ThreadFactory threads;
    private final int maxPendingPerKey, maxKeys;
    private final long idleTimeoutNanos;
    private final Thread sweeper;
    private volatile boolean shutdown;

    KeyedRouteExecutor(String name, int maxPendingPerKey, Duration idleTimeout, int maxKeys) {
        threads = Thread.ofVirtual().inheritInheritableThreadLocals(false).name(name + "-", 0).factory();
        this.maxPendingPerKey = maxPendingPerKey;
        this.maxKeys = maxKeys;
        idleTimeoutNanos = idleTimeout.toNanos();
        sweeper = Thread.ofVirtual().inheritInheritableThreadLocals(false).name(name + "-sweeper").start(this::sweepUntilShutdown);
    }

    @Override public void execute(long routeKey, Runnable task) { add(routeKey, task, maxPendingPerKey, maxKeys); }

    @Override public void handOn(long routeKey, Runnable task) { add(routeKey, task, Integer.MAX_VALUE, Integer.MAX_VALUE); }

    /**
     * The producer that takes an idle key starts its thread with the first task. Only tasks that arrive
     * while the key is busy need a queue node. A key retired by the sweeper gets a new queue.
     */
    private void add(long routeKey, Runnable task, int maxWaiting, int mostKeys) {
        Objects.requireNonNull(task, "task");
        KeyQueue queue;
        int pending;
        do {
            if (shutdown) throw new GameRuntimeException(ROUTE_EXECUTOR_CLOSED, "the executor is shut down");
            queue = queues.get(routeKey);
            if (queue == null) {
                queue = maxKeys == RouteExecutors.DEFAULT_MAX_KEYS
                        ? queues.computeIfAbsent(routeKey, key -> new KeyQueue())
                        : registerLimited(routeKey, mostKeys);
                // Termination may have seen an empty map before this entry was published.
                if (shutdown && queue.retire()) queues.remove(routeKey, queue);
            }
            pending = queue.countIn(routeKey, maxWaiting);
            if (pending == RETIRED) queues.remove(routeKey, queue);
        } while (pending == RETIRED);
        if (pending == 0) {
            queue.first = task;
            threads.newThread(queue).start();
        } else {
            queue.waiting().offer(task);
        }
    }

    /** All new keys in a bounded executor share this check, even when handOn bypasses the limit. */
    private KeyQueue registerLimited(Long key, int mostKeys) {
        synchronized (queues) {
            KeyQueue queue = queues.get(key);
            if (queue != null) return queue;
            if (queues.size() >= mostKeys)
                throw new GameRuntimeException(ROUTE_EXECUTOR_OVERLOADED, "already " + mostKeys + " route keys");
            queue = new KeyQueue();
            queues.put(key, queue);
            return queue;
        }
    }

    /** Retires every queue idle for the timeout, once per timeout; a compare-and-set leaves alone any that just got work. */
    private void sweepUntilShutdown() {
        long intervalMillis = Math.max(1, idleTimeoutNanos / 1_000_000);
        while (!shutdown) {
            try {
                Thread.sleep(intervalMillis);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.nanoTime();
            queues.forEach((key, queue) -> {
                if (queue.isIdle() && now - queue.idleSince >= idleTimeoutNanos && queue.retire())
                    queues.remove(key, queue);
            });
            LOG.log(Level.DEBUG, () -> "Idle route sweep finished; " + queues.mappingCount() + " keys remain");
        }
    }

    @Override public void shutdown() {
        shutdown = true;
        sweeper.interrupt();
    }

    /** Retires each queue as it drains, looking every millisecond; terminated once none is left. */
    @Override public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        long deadline = System.nanoTime() + unit.toNanos(timeout);
        boolean terminated = shutdown && retireDrained();
        while (!terminated && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(1);
            terminated = shutdown && retireDrained();
        }
        return terminated;
    }

    /** Retires every drained queue, a compare-and-set leaving alone any at work; whether none is left. */
    private boolean retireDrained() {
        queues.forEach((key, queue) -> {
            if (queue.retire()) queues.remove(key, queue);
        });
        return queues.isEmpty();
    }

    boolean hasPending() {
        for (KeyQueue queue : queues.values()) if (queue.pending > 0) return true;
        return false;
    }

    void collect(PendingTasks sample) {
        for (KeyQueue queue : queues.values()) sample.add(queue.pending);
    }

    @Override public long pending() {
        long pending = 0;
        for (KeyQueue queue : queues.values()) pending += Math.max(0, queue.pending);
        return pending;
    }

    @Override public long maxPending() {
        long most = 0;
        for (KeyQueue queue : queues.values()) most = Math.max(most, queue.pending);
        return most;
    }

    @Override public long routes() { return queues.mappingCount(); }

    @Override public String toString() {
        return "virtualThreads(maxPendingPerKey=" + maxPendingPerKey + ", idleTimeout=" + Duration.ofNanos(idleTimeoutNanos)
                + (maxKeys == RouteExecutors.DEFAULT_MAX_KEYS ? "" : ", maxKeys=" + maxKeys) + ")";
    }

    /** Queues in the map, busy or idle. */
    int queueCount() { return queues.size(); }

    KeyQueue queue(long key) { return queues.get(key); }

    static final class KeyQueue implements Runnable {
        private static final VarHandle PENDING, TASKS;
        static {
            try {
                MethodHandles.Lookup lookup = MethodHandles.lookup();
                PENDING = lookup.findVarHandle(KeyQueue.class, "pending", int.class);
                TASKS = lookup.findVarHandle(KeyQueue.class, "tasks", Queue.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        /** Only the producer that changed pending from zero to one writes this. Thread.start publishes it. */
        private Runnable first;
        volatile Queue<Runnable> tasks;
        /** Tasks counted in and not yet run to the end, the running one included; RETIRED once retired. */
        private volatile int pending;
        /** When the queue last went idle; written by its drain, read by the sweeper after the count. */
        volatile long idleSince = System.nanoTime();

        /** Concurrent producers can be the first to queue a task on this key. */
        private Queue<Runnable> waiting() {
            Queue<Runnable> queue = tasks;
            if (queue != null) return queue;
            queue = new ConcurrentLinkedQueue<>();
            return TASKS.compareAndSet(this, null, queue) ? queue : tasks;
        }

        @Override public void run() {
            Runnable task = first;
            first = null;
            int ran = 0;
            for (;;) {
                try {
                    task.run();
                } catch (Throwable failure) {
                    LOG.log(Level.ERROR, "Route task escaped the runtime", failure);
                }
                if (pending == 1) idleSince = System.nanoTime();
                if ((int) PENDING.getAndAdd(this, -1) == 1) return;
                Thread.interrupted(); // The next task on this virtual thread starts with a clear interrupt status.
                if (++ran % YIELD_EVERY == 0) Thread.yield();
                Queue<Runnable> queue = waiting();
                while ((task = queue.poll()) == null) Thread.onSpinWait(); // counted in, queued a moment later
            }
        }

        /**
         * Counts one more task in and returns the count before it, or RETIRED, counting nothing, for a retired queue.
         * Throws ROUTE_EXECUTOR_OVERLOADED when {@code maxWaiting} tasks wait besides the running one.
         */
        int countIn(long routeKey, int maxWaiting) {
            int count;
            do {
                count = pending;
                if (count == RETIRED) return RETIRED;
                if (count > maxWaiting)
                    throw new GameRuntimeException(ROUTE_EXECUTOR_OVERLOADED, "route key " + routeKey + " already has " + maxWaiting + " tasks waiting");
            } while (!PENDING.compareAndSet(this, count, count + 1));
            return count;
        }

        /** Idle: in the map with nothing counted in. */
        boolean isIdle() { return pending == 0; }

        boolean retire() { return PENDING.compareAndSet(this, 0, RETIRED); }
    }
}
