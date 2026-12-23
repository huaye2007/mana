package cn.managame.runtime.executor;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** Internal readings for GameRuntime. Not API. Only the two gauges share a sample. */
public final class PendingTasks {
    private static final long WINDOW = TimeUnit.MILLISECONDS.toNanos(10);
    private final RouteExecutor executor;
    private final LongSupplier clock;
    private long total, maximum, sampledAt;
    private boolean available, nextIsMaximum;

    public PendingTasks(RouteExecutor executor) { this(executor, System::nanoTime); }

    PendingTasks(RouteExecutor executor, LongSupplier clock) {
        this.executor = executor;
        this.clock = clock;
    }

    /** Always live, including while a metrics backend is collecting. */
    public boolean hasPending() {
        if (executor instanceof KeyedRouteExecutor keyed) return keyed.hasPending();
        if (executor instanceof StripedRouteExecutor striped) return striped.hasPending();
        return executor.pending() > 0;
    }

    public long total() { return read(false); }

    public long maximum() { return read(true); }

    /** A second read of the same gauge starts another sample, even inside the window. */
    private synchronized long read(boolean max) {
        if (available && max == nextIsMaximum && clock.getAsLong() - sampledAt < WINDOW) {
            available = false;
        } else {
            total = maximum = 0;
            if (executor instanceof KeyedRouteExecutor keyed) keyed.collect(this);
            else if (executor instanceof StripedRouteExecutor striped) striped.collect(this);
            else return max ? executor.maxPending() : executor.pending();
            sampledAt = clock.getAsLong();
            available = true;
            nextIsMaximum = !max;
        }
        return max ? maximum : total;
    }

    void add(long count) {
        if (count <= 0) return;
        total += count;
        maximum = Math.max(maximum, count);
    }
}
