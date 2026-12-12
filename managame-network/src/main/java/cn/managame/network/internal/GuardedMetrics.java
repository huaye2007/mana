package cn.managame.network.internal;

import cn.managame.metrics.Counter;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import java.lang.System.Logger.Level;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * Internal to the transports. A broken meter must not interrupt delivery, buffer ownership or shutdown.
 * Report the first failure per binding and keep trying existing counters without logging per message.
 */
public final class GuardedMetrics implements Metrics {
    private final Metrics backend;
    private final System.Logger logger;
    private final AtomicBoolean reported = new AtomicBoolean();

    private GuardedMetrics(Metrics backend, System.Logger logger) {
        this.backend = backend;
        this.logger = logger;
    }

    public static Metrics of(Metrics backend, System.Logger logger) {
        return backend == Metrics.noop() || backend instanceof GuardedMetrics ? backend : new GuardedMetrics(backend, logger);
    }

    @Override public Counter counter(String name, String... tags) {
        try {
            Counter counter = backend.counter(name, tags);
            return amount -> {
                try { counter.increment(amount); }
                catch (RuntimeException e) { failed(name, e); }
            };
        } catch (RuntimeException e) {
            failed(name, e);
            return Metrics.noop().counter(name, tags);
        }
    }

    @Override public Meter counter(String name, LongSupplier count, String... tags) {
        try { return guard(name, backend.counter(name, count, tags)); }
        catch (RuntimeException e) { failed(name, e); return () -> {}; }
    }

    @Override public Meter gauge(String name, DoubleSupplier value, String... tags) {
        try { return guard(name, backend.gauge(name, value, tags)); }
        catch (RuntimeException e) { failed(name, e); return () -> {}; }
    }

    private Meter guard(String name, Meter meter) {
        return () -> {
            try { meter.close(); }
            catch (RuntimeException e) { failed(name, e); }
        };
    }

    private void failed(String name, RuntimeException cause) {
        if (reported.compareAndSet(false, true)) logger.log(Level.ERROR, "Metrics backend failed reporting " + name, cause);
    }
}
