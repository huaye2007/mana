package cn.managame.runtime.timer;

import static cn.managame.FrameworkErrorCodes.RUNTIME_CLOSED;

import cn.managame.runtime.Context;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameRuntimeException;
import cn.managame.runtime.GameTask;
import cn.managame.runtime.annotation.AnnotatedMethod;
import cn.managame.runtime.time.GameTime;
import io.netty.util.HashedWheelTimer;
import io.netty.util.Timeout;
import io.netty.util.TimerTask;
import java.lang.System.Logger.Level;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.UndeclaredThrowableException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs tasks later, periodically or at calendar times on a route, through the runtime:
 *
 * <pre>{@code
 * timer.after(Duration.ofSeconds(30), context -> buffs.expire(context));      // the current task's route
 * timer.every(GameContext.of(WORLD, 1), Duration.ofMinutes(1), context -> world.tick());
 * timer.cron(GameContext.of(WORLD, 1), "0 0 5 * * *", context -> world.resetDaily());  // at five every morning
 * timer.register(List.of(new DailyJobs()));                                           // its {@link Cron} methods
 * }</pre>
 *
 * Every timer needs a registered domain and a nonzero route key. Invalid routes fail before scheduling.
 * Timers live on a hashed timing wheel, so adding and cancelling one costs the same however many there are,
 * which suits a timer per player. The default tick is 10 ms. A burst of due timers or a busy route can delay execution.
 * The wheel's single thread only hands due tasks to the runtime, so business logic never runs on it and
 * ordering with the route's other tasks holds. All deadlines follow {@link GameTime}. On a clock change the
 * wheel reschedules pending deadlines asynchronously. Moving back leaves the next deadline in place, so a
 * registration does not repeat times it already handled. A periodic timer keeps a fixed rate. A late wheel
 * tries one firing and skips to the first future period on the original schedule. A firing is also skipped
 * if the previous one has not finished or the runtime
 * refuses it for load. Each wheel warns at most once every five seconds and logs details at DEBUG.
 * The timer stops when the runtime shuts down.
 * A timer due once has no later firing, so it runs however full its route is, and is lost only to a runtime shut down.
 * A timer cancelled on its own route does not run afterwards, even when a firing already waits there. Each firing of a
 * periodic or cron timer set with a GameContext runs with a copy of it, so what a firing {@link Context#put}s in its
 * context, such as a trace id an interceptor gives it, is its own.
 * A firing refused by an interceptor calls {@link GameTask#refused} on its route. A submission refused by the
 * runtime calls it on the wheel thread, for non-blocking cleanup only. Cancelling or skipping a firing calls neither
 * the task nor its refusal callback.
 */
public final class GameTimer implements AutoCloseable {
    public static final Duration DEFAULT_TICK = Duration.ofMillis(10);
    private static final int WHEEL_SIZE = 512;
    private static final ScopedValue<GameTimer> CURRENT_WHEEL = ScopedValue.newInstance();
    private static final System.Logger LOG = System.getLogger("cn.managame.runtime.timer");
    private static final long WARNING_INTERVAL = TimeUnit.SECONDS.toNanos(5);
    private final GameRuntime runtime;
    private volatile HashedWheelTimer wheel;
    private final Set<Firing<?>> pending = ConcurrentHashMap.newKeySet();
    private final Runnable unsubscribe;
    private final AtomicBoolean refreshQueued = new AtomicBoolean();
    /** Only the wheel thread reports skipped and refused firings. */
    private long lastWarning = System.nanoTime() - WARNING_INTERVAL;

    public GameTimer(GameRuntime runtime) { this(runtime, DEFAULT_TICK); }

    /** The wheel checks for due timers once per {@code tick}, at least one millisecond. */
    public GameTimer(GameRuntime runtime, Duration tick) {
        this.runtime = Objects.requireNonNull(runtime, "runtime");
        if (tick.toMillis() < 1) throw new IllegalArgumentException("tick must be at least one millisecond");
        wheel = new HashedWheelTimer(worker -> Thread.ofPlatform().inheritInheritableThreadLocals(false).name("game-timer")
                .daemon().unstarted(() -> ScopedValue.where(CURRENT_WHEEL, this).run(worker)),
                tick.toNanos(), TimeUnit.NANOSECONDS, WHEEL_SIZE, false, -1);
        unsubscribe = GameTime.onChange(this::clockChanged);
    }

    /**
     * Runs {@code task} once after {@code delay} on the route of the task calling this, with a plain copy of its
     * context: same route and metadata, but a request is not answered from the timer. Must be called from a game
     * task.
     */
    public Scheduled after(Duration delay, GameTask<? super GameContext> task) {
        return after(GameContext.copyOf(Context.current()), delay, task);
    }

    /** Runs once after {@code delay} in game time. An invalid route throws IllegalArgumentException. */
    public <C extends Context> Scheduled after(C context, Duration delay, GameTask<? super C> task) {
        runtime.checkRoute(context.domain(), context.routeKey());
        Firing<C> firing = new Firing<>(context, task, 0, null);
        long nanos = nanos(delay);
        if (nanos == 0) firing.arm(0);
        else firing.start(GameTime.clock().instant().plusNanos(nanos));
        return firing;
    }

    /** Runs once at the given game time in epoch milliseconds, on a plain copy of the calling task's context. */
    public Scheduled at(long epochMillis, GameTask<? super GameContext> task) {
        return at(GameContext.copyOf(Context.current()), epochMillis, task);
    }

    /**
     * Runs once on the given route when {@link GameTime#currentTimeMillis()} reaches {@code epochMillis}.
     * A deadline already reached is submitted on the next wheel tick. An invalid route throws
     * IllegalArgumentException. As with {@code after}, load cannot refuse the firing.
     */
    public <C extends Context> Scheduled at(C context, long epochMillis, GameTask<? super C> task) {
        runtime.checkRoute(context.domain(), context.routeKey());
        Firing<C> firing = new Firing<>(context, task, 0, null);
        firing.start(Instant.ofEpochMilli(epochMillis));
        return firing;
    }

    /** Runs {@code task} every {@code period}, first after one period, on the calling task's route; see {@link #after(Duration, GameTask)}. */
    public Scheduled every(Duration period, GameTask<? super GameContext> task) {
        return every(GameContext.copyOf(Context.current()), period, task);
    }

    /**
     * Runs first after one period of game time and then at a fixed rate, skipping missed periods without a burst of catch-up
     * firings. An unregistered domain throws IllegalArgumentException.
     */
    public <C extends Context> Scheduled every(C context, Duration period, GameTask<? super C> task) {
        runtime.checkRoute(context.domain(), context.routeKey());
        long nanos = nanos(period);
        if (nanos <= 0) throw new IllegalArgumentException("period must be positive");
        Firing<C> firing = new Firing<>(context, task, nanos, null);
        firing.start(GameTime.clock().instant().plusNanos(nanos));
        return firing;
    }

    /**
     * Runs {@code task} with {@code context} whenever {@code expression} matches on {@link GameTime}, in its zone. The
     * expression has six fields, second, minute, hour, day of month, month and day of week, each {@code *}, a value, a
     * range {@code a-b}, a list {@code a,b}, or a step, a value, range or {@code *} followed by {@code /n}; months may be
     * named JAN to DEC and days of week SUN to SAT, or 0 to 7 with both 0 and 7 Sunday, and {@code ?} is the same as
     * {@code *}. When both the day of month and the day of week name days, a day matching either fires, as in Unix cron.
     * {@code L}, {@code W} and {@code #} are not supported. A malformed expression, one naming no day that exists, or an
     * invalid route throws IllegalArgumentException.
     * <p>
     * Crossing one or more scheduled times in the same zone attempts one firing, then resumes after the new
     * time. Moving back does not repeat a firing. Changing zone finds the next match in the new zone.
     * A local time daylight saving skips does not fire, one it repeats fires once. Times while the process was
     * down are not made up. Overlap and load follow the same rules as for a periodic timer.
     */
    public <C extends Context> Scheduled cron(C context, String expression, GameTask<? super C> task) {
        runtime.checkRoute(context.domain(), context.routeKey());
        Firing<C> firing = new Firing<>(context, task, 0, CronExpression.parse(expression));
        firing.start(null);
        LOG.log(Level.DEBUG, () -> "Scheduled a task at '" + expression + "' in domain " + context.domain() + ", route key " + context.routeKey());
        return firing;
    }

    /**
     * Schedules every {@link Cron} method of the given objects, each with {@code GameContext.of(domain, routeKey)}, as
     * {@link #cron(Context, String, GameTask)} does, and returns their timers. A static method, one taking anything but
     * nothing or one GameContext, a bad expression or an invalid route throws IllegalArgumentException.
     * In that case nothing is scheduled.
     */
    public List<Scheduled> register(Collection<?> targets) {
        List<CronJob> jobs = new ArrayList<>();
        for (Object target : targets)
            for (Method method : AnnotatedMethod.methods(target, Cron.class)) jobs.add(CronJob.of(runtime, target, method));
        List<Scheduled> scheduled = new ArrayList<>(jobs.size());
        for (CronJob job : jobs) {
            Firing<GameContext> firing = new Firing<>(job.context(), job.task(), 0, job.cron());
            firing.start(null);
            scheduled.add(firing);
            LOG.log(Level.INFO, () -> "Scheduled " + job.name() + " at '" + job.cron() + "' in domain " + job.context().domain()
                    + ", route key " + job.context().routeKey());
        }
        return scheduled;
    }

    /**
     * Timers by key, for the application to keep with the state of one route in memory, such as a player online, and
     * cancel by key or all at once; see {@link TimerGroup}. It keeps no context, as the timer keeps none: each of its
     * timers takes one as it is set. The timer keeps no groups.
     */
    public TimerGroup group() { return new TimerGroup(this); }

    /**
     * Cancels every timer; a firing already handed to the runtime may still run. A timer added afterwards is cancelled
     * as it is made and never fires, so a task still finishing while the application shuts down sets its timers as ever.
     * A call on this timer's wheel thread throws IllegalStateException before changing its state.
     */
    @Override public void close() {
        if (CURRENT_WHEEL.isBound() && CURRENT_WHEEL.get() == this)
            throw new IllegalStateException("A timer cannot close its own wheel thread");
        HashedWheelTimer current = wheel;
        if (current == null) return;
        wheel = null;
        unsubscribe.run();
        // Netty retains unprocessed timeouts after stop. Cancel deadlines first and detach the wheel
        // even for zero-delay tasks, which bypass pending.
        for (Firing<?> firing : pending) firing.cancel();
        for (Timeout timeout : current.stop())
            if (timeout.task() instanceof Firing<?> firing) firing.cancel();
    }

    /** Clock setters only signal the wheel. Only its thread replaces timeouts or hands off due work. */
    private void clockChanged() {
        HashedWheelTimer current = wheel;
        if (current == null || pending.isEmpty() || !refreshQueued.compareAndSet(false, true)) return;
        try {
            current.newTimeout(ignored -> {
                refreshQueued.set(false);
                Clock clock = GameTime.clock();
                for (Firing<?> firing : pending) {
                    if (wheel == null || clock != GameTime.clock()) break;
                    firing.reschedule(clock);
                }
            }, 0, TimeUnit.NANOSECONDS);
        } catch (IllegalStateException closed) {
            // A clock change raced with close.
        }
    }

    /** A checked {@link Cron} method, ready to schedule. */
    private record CronJob(String name, GameContext context, CronExpression cron, GameTask<GameContext> task) {
        static CronJob of(GameRuntime runtime, Object target, Method method) {
            String name = method.getDeclaringClass().getName() + "#" + method.getName();
            Cron cron = method.getAnnotation(Cron.class);
            Class<?>[] parameters = method.getParameterTypes();
            if (Modifier.isStatic(method.getModifiers())) throw new IllegalArgumentException(name + " must not be static");
            if (parameters.length > 1 || parameters.length == 1 && !parameters[0].isAssignableFrom(GameContext.class))
                throw new IllegalArgumentException(name + " must take nothing or a GameContext");
            runtime.checkRoute(cron.domain(), cron.routeKey());
            MethodHandle call;
            try {
                method.setAccessible(true);
                call = MethodHandles.lookup().unreflect(method).bindTo(target);
                if (parameters.length == 0) call = MethodHandles.dropArguments(call, 0, GameContext.class);
                call = call.asType(MethodType.methodType(void.class, GameContext.class));
            } catch (IllegalAccessException | RuntimeException e) {
                throw new IllegalArgumentException("Cannot use " + name, e);
            }
            MethodHandle invoker = call;
            GameTask<GameContext> task = context -> {
                try {
                    invoker.invokeExact(context);
                } catch (Exception | Error e) {
                    throw e;
                } catch (Throwable e) {
                    throw new UndeclaredThrowableException(e);
                }
            };
            return new CronJob(name, GameContext.of(cron.domain(), cron.routeKey()), CronExpression.parse(cron.value()), task);
        }
    }

    private static long nanos(Duration duration) {
        if (duration.isNegative()) throw new IllegalArgumentException("Duration must not be negative: " + duration);
        return duration.toNanos();
    }

    /** Whole periods after the firing already attempted, including one due exactly now. */
    static long missedPeriods(Instant due, Instant now, long period) {
        return now.isAfter(due) ? due.until(now, ChronoUnit.NANOS) / period : 0;
    }

    private void warn(Context context, String reason) {
        long now = System.nanoTime();
        if (now - lastWarning >= WARNING_INTERVAL) {
            lastWarning = now;
            LOG.log(Level.WARNING, "Timer firing " + reason + " in domain " + context.domain()
                    + ". Further warnings suppressed for 5 seconds");
        }
        LOG.log(Level.DEBUG, () -> "Timer firing " + reason + ", domain=" + context.domain() + ", routeKey=" + context.routeKey());
    }

    private final class Firing<C extends Context> implements TimerTask, Scheduled, GameTask<C> {
        static final int ACTIVE = 0, FIRED = 1, CANCELLED = 2;
        private static final VarHandle STATE;
        static {
            try {
                STATE = MethodHandles.lookup().findVarHandle(Firing.class, "state", int.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        private volatile int state = ACTIVE;
        private final C context;
        private final GameTask<? super C> task;
        /** Zero for a one-shot or cron timer. */
        private final long periodNanos;
        /** Null unless a cron timer. */
        private final CronExpression cron;
        /** Absolute game deadline. Only a zero-delay handoff goes straight onto the wheel without one. */
        private Instant due;
        private ZoneId zone;
        private volatile Timeout timeout;
        /** Whether the last firing was handed to the runtime and has not finished: set on the wheel's thread, cleared on the route. */
        private volatile boolean handed;

        Firing(C context, GameTask<? super C> task, long periodNanos, CronExpression cron) {
            this.context = Objects.requireNonNull(context, "context");
            this.task = Objects.requireNonNull(task, "task");
            this.periodNanos = periodNanos;
            this.cron = cron;
        }

        /** Publish before reading the clock so a concurrent change either sees this timer or is already visible. */
        synchronized void start(Instant deadline) {
            due = deadline;
            pending.add(this);
            if (wheel == null) {
                cancel();
                return;
            }
            try {
                Clock clock = GameTime.clock();
                schedule(clock, clock.instant());
            } catch (RuntimeException failure) {
                pending.remove(this);
                throw failure;
            }
        }

        synchronized void reschedule(Clock clock) {
            Timeout current = timeout;
            if (state == ACTIVE && (current == null || current.cancel())) schedule(clock, clock.instant());
        }

        private void schedule(Clock clock, Instant now) {
            if (cron != null && !clock.getZone().equals(zone)) {
                zone = clock.getZone();
                due = Instant.ofEpochMilli(cron.next(now.toEpochMilli(), zone));
            }
            if (!due.isAfter(now)) arm(0);
            else if (GameTime.isFixed(clock)) timeout = null;
            else if (due.getEpochSecond() - now.getEpochSecond() >= TimeUnit.NANOSECONDS.toSeconds(Long.MAX_VALUE))
                arm(Long.MAX_VALUE);
            else arm(now.until(due, ChronoUnit.NANOS));
        }

        void arm(long delayNanos) {
            HashedWheelTimer current = wheel;
            if (current == null) {
                cancel();
                return;
            }
            Timeout next;
            try {
                next = current.newTimeout(this, delayNanos, TimeUnit.NANOSECONDS);
            } catch (IllegalStateException closed) { // the wheel takes none once stopped
                cancel();
                return;
            }
            timeout = next;
            // Cancellation or a zero-delay firing can finish before newTimeout returns.
            if (state != ACTIVE) {
                timeout = null;
                next.cancel();
            }
        }

        @Override public void run(Timeout expired) {
            if (state != ACTIVE) return;
            if (due == null) {
                fire();
                return;
            }
            // Wait for initial registration if the first tick raced with newTimeout returning.
            synchronized (this) {
                if (expired != timeout) return;
            }
            Clock clock = GameTime.clock();
            Instant now = clock.instant();
            if (now.isBefore(due) || cron != null && !clock.getZone().equals(zone)) {
                schedule(clock, now);
                return;
            }
            if (once()) pending.remove(this);
            fire();
            if (once() || state != ACTIVE) return;
            clock = GameTime.clock();
            now = clock.instant();
            if (cron != null) {
                if (clock.getZone().equals(zone))
                    due = Instant.ofEpochMilli(cron.next(Math.max(now.toEpochMilli(), due.toEpochMilli()), zone));
                schedule(clock, now);
                return;
            }
            long missed = missedPeriods(due, now, periodNanos);
            due = due.plusNanos(missed * periodNanos).plusNanos(periodNanos);
            schedule(clock, now);
            if (missed != 0) {
                runtime.timerSkipped(context.domain(), missed);
                warn(context, "skipped because the wheel missed one or more periods");
            }
        }

        private boolean once() { return periodNanos == 0 && cron == null; }

        /**
         * What a firing of a timer that repeats runs with: a copy of a GameContext, as each firing is a task of its own
         * and what one puts in its context is not for the next; any other context as it is.
         */
        @SuppressWarnings("unchecked") // a GameContext is final, so its copy is a C too
        private C firingContext() { return context instanceof GameContext plain ? (C) GameContext.copyOf(plain) : context; }

        /**
         * Hands the task to the runtime, unless the last firing has not finished; a refusal is logged, and one because
         * the runtime is closed stops the timer. A one-shot timer goes past the limits on load, as it has no later firing
         * to make up for one refused; a periodic or cron timer keeps to them and skips.
         */
        private void fire() {
            if (handed) {
                runtime.timerSkipped(context.domain());
                warn(context, "skipped because the previous firing has not finished");
                return;
            }
            handed = true;
            try {
                if (once()) runtime.handOn(context, this);
                else runtime.execute(firingContext(), this);
            } catch (GameRuntimeException refused) {
                if (refused.getSuppressed().length != 0)
                    LOG.log(Level.ERROR, "Failed to handle a refused timer firing in domain " + context.domain(), refused);
                if (refused.errorCode() == RUNTIME_CLOSED) {
                    cancel();
                    return;
                }
                warn(context, "refused by the runtime");
            } catch (RuntimeException e) {
                LOG.log(Level.ERROR, "Timer firing failed; domain=" + context.domain(), e);
            }
        }

        /** Cancellation wins until the firing starts, whether it runs or is refused. */
        private boolean begin() {
            if (!once()) return state == ACTIVE;
            if (!STATE.compareAndSet(this, ACTIVE, FIRED)) return false;
            timeout = null;
            return true;
        }

        @Override public void run(C context) throws Exception {
            try {
                if (begin()) task.run(context);
            } finally {
                handed = false;
            }
        }

        @Override public void refused(C context) {
            try {
                if (begin()) task.refused(context);
            } finally {
                handed = false;
            }
        }

        @Override public boolean cancel() {
            if (!STATE.compareAndSet(this, ACTIVE, CANCELLED)) return false;
            if (due != null || cron != null) pending.remove(this);
            Timeout current = timeout;
            timeout = null;
            if (current != null) current.cancel();
            return true;
        }

        @Override public boolean isDone() { return state != ACTIVE; }
    }
}
