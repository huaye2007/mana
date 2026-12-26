package cn.managame.runtime.executor;

import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_CLOSED;
import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_OVERLOADED;

import cn.managame.runtime.GameRuntimeException;
import java.lang.System.Logger.Level;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.LockSupport;
import java.util.function.LongSupplier;

/** One FIFO per platform thread. All keys on the same thread share its queue and its waiting limit. */
final class StripedRouteExecutor implements RouteExecutor {
    private static final System.Logger LOG = System.getLogger("cn.managame.runtime");
    private static final int SIZE = 1024, BATCH = 64;
    private static final int CURSOR = 16;
    private static final int IDLE_SPINS = 32, BUSY_SPINS = 256;
    private static final long SHORT_WAIT_NANOS = TimeUnit.MICROSECONDS.toNanos(8);
    private final Stripe[] stripes;
    private final int maxPendingPerThread;
    private final CountDownLatch terminated;

    StripedRouteExecutor(String name, int threads, int maxPendingPerThread) {
        stripes = new Stripe[threads];
        this.maxPendingPerThread = maxPendingPerThread;
        terminated = new CountDownLatch(threads);
        for (int i = 0; i < threads; i++) stripes[i] = new Stripe(name + "-" + i);
    }

    private Stripe stripe(long routeKey) {
        // Fibonacci hashing spreads keys with fixed low bits. Scale the unsigned high half to the thread count.
        long hash = (routeKey * 0x9e3779b97f4a7c15L) >>> 32;
        return stripes[(int) ((hash * stripes.length) >>> 32)];
    }

    @Override public void execute(long routeKey, Runnable task) { stripe(routeKey).offer(task, maxPendingPerThread); }

    @Override public void handOn(long routeKey, Runnable task) { stripe(routeKey).offer(task, Long.MAX_VALUE); }

    @Override public LongSupplier completedTasks() {
        return () -> {
            long completed = 0;
            for (Stripe stripe : stripes) completed += stripe.completed();
            return completed;
        };
    }

    boolean hasPending() {
        for (Stripe stripe : stripes) if (stripe.pending() > 0) return true;
        return false;
    }

    void collect(PendingTasks sample) {
        for (Stripe stripe : stripes) sample.add(stripe.pending());
    }

    @Override public long pending() {
        long pending = 0;
        for (Stripe stripe : stripes) pending += stripe.pending();
        return pending;
    }

    @Override public long maxPending() {
        long most = 0;
        for (Stripe stripe : stripes) most = Math.max(most, stripe.pending());
        return most;
    }

    @Override public String toString() { return "striped(" + stripes.length + (stripes.length == 1 ? " thread)" : " threads)"); }

    @Override public void shutdown() {
        for (Stripe stripe : stripes) stripe.close();
    }

    @Override public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return terminated.await(timeout, unit);
    }

    /** Producers reserve consecutive slots. Closing sets the sign bit in the very same cursor. */
    private static final class Chunk {
        final long base;
        final boolean fits;
        final AtomicInteger write = new AtomicInteger();
        final AtomicReferenceArray<Runnable> slots = new AtomicReferenceArray<>(SIZE);
        volatile Chunk next;

        Chunk(long base, long completed, int maxWaiting) {
            this.base = base;
            // Completions never go backwards. If the last slot fits now, every slot will fit.
            fits = base + SIZE - 1 - completed <= maxWaiting;
        }
    }

    private final class Stripe implements Runnable {
        final Thread worker;
        // Keep the worker's per-task write off the cache lines the producers read.
        private final AtomicLongArray read = new AtomicLongArray(2 * CURSOR);
        private Chunk head = new Chunk(0, 0, maxPendingPerThread);
        private volatile Chunk tail = head;
        private volatile boolean sleeping;

        Stripe(String name) { worker = Thread.ofPlatform().inheritInheritableThreadLocals(false).name(name).unstarted(this); }

        long completed() { return read.get(CURSOR); }

        long pending() {
            long first = completed();
            Chunk chunk = tail;
            return chunk.base + (chunk.write.get() & Integer.MAX_VALUE) - first;
        }

        void offer(Runnable task, long maxWaiting) {
            Objects.requireNonNull(task, "task");
            for (;;) {
                Chunk chunk = tail;
                int slot = chunk.write.get();
                if (slot < 0) throw new GameRuntimeException(ROUTE_EXECUTOR_CLOSED, "the striped executor is shut down");
                // The consumer keeps the front slot until the task finishes. Only the rest count as waiting.
                if (!chunk.fits && maxWaiting != Long.MAX_VALUE && chunk.base + slot - completed() > maxWaiting)
                    throw new GameRuntimeException(ROUTE_EXECUTOR_OVERLOADED, worker.getName() + " is full");
                if (slot == SIZE) {
                    extend(chunk);
                    continue;
                }
                if (!chunk.write.compareAndSet(slot, slot + 1)) continue;
                chunk.slots.set(slot, task);
                if (chunk.base == 0 && slot == 0) worker.start();
                else if (sleeping) LockSupport.unpark(worker);
                return;
            }
        }

        private synchronized void extend(Chunk full) {
            if (tail == full && full.write.get() == SIZE)
                tail = full.next = new Chunk(full.base + SIZE, completed(), maxPendingPerThread);
        }

        synchronized void close() {
            int last = tail.write.getAndUpdate(n -> n | Integer.MIN_VALUE);
            if (last < 0) return;
            if (tail.base == 0 && last == 0) terminated.countDown();
            else if (sleeping) LockSupport.unpark(worker);
        }

        @Override public void run() {
            int slot = 0, spins = IDLE_SPINS;
            for (;;) {
                if (slot == SIZE && head.next != null) {
                    head = head.next;
                    slot = 0;
                }
                int end = Math.min(slot + BATCH, head.write.get() & Integer.MAX_VALUE);
                int start = slot;
                while (slot < end) {
                    Runnable task = head.slots.getAcquire(slot);
                    if (task == null) break; // The producer reserved this slot but has yet to publish.
                    head.slots.setPlain(slot, null);
                    Thread.interrupted();
                    try {
                        task.run();
                    } catch (Throwable failure) {
                        LOG.log(Level.ERROR, "Route task escaped the runtime", failure);
                    }
                    read.lazySet(CURSOR, head.base + ++slot);
                }
                if (slot != start || spin(slot, spins)) continue;
                // Grow only on quick wakeups. A spin that found work already had enough time.
                long waitingSince = System.nanoTime();
                if (!awaitTask(slot)) break;
                spins = System.nanoTime() - waitingSince < SHORT_WAIT_NANOS
                        ? Math.min(spins * 2, BUSY_SPINS) : IDLE_SPINS;
            }
            terminated.countDown();
        }

        private boolean ready(int slot) {
            return slot == SIZE ? head.next != null : head.slots.get(slot) != null;
        }

        private boolean spin(int slot, int spins) {
            for (int i = 0; i < spins; i++) {
                if (ready(slot)) return true;
                Thread.onSpinWait();
            }
            return false;
        }

        private boolean awaitTask(int slot) {
            // Publish the intent to park before rechecking both the next slot and the close boundary.
            sleeping = true;
            int end = head.write.get();
            boolean done = end < 0 && slot == (end & Integer.MAX_VALUE);
            if (!done && !ready(slot)) {
                LockSupport.park(this);
                Thread.interrupted();
            }
            sleeping = false;
            return !done;
        }
    }
}
