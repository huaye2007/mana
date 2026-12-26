package cn.managame.runtime;

import static cn.managame.FrameworkErrorCodes.RUNTIME_CLOSED;
import static cn.managame.FrameworkErrorCodes.RUNTIME_EXECUTION_ERROR;

import cn.managame.FrameworkErrorCodes;
import cn.managame.metrics.Counter;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import cn.managame.runtime.executor.PendingTasks;
import cn.managame.runtime.executor.RouteExecutor;
import cn.managame.runtime.timer.Scheduled;
import java.lang.System.Logger.Level;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;

/**
 * The single entry for business logic. {@link #execute} runs a GameTask on its context's route: tasks with the
 * same domain and route key run one at a time in submission order, tasks of other keys or domains run
 * independently. Each domain has its own RouteExecutor, which decides the threads:
 *
 * <pre>{@code
 * GameRuntime runtime = GameRuntime.builder()
 *         .domain(PLAYER, RouteExecutors.virtualThreads())
 *         .domain(WORLD, RouteExecutors.striped(4))
 *         .build();
 * runtime.execute(GameContext.of(PLAYER, playerId, PLAYER_ID, playerId), context -> player.levelUp());
 * }</pre>
 *
 * {@link TaskInterceptor}s added with {@link Builder#intercept} run around every task, whichever entry gave it.
 */
public final class GameRuntime implements AutoCloseable {
    static final ScopedValue<Context> CURRENT = ScopedValue.newInstance();
    private static final ScopedValue<GameRuntime> REPORTING_FAILURE = ScopedValue.newInstance();
    private static final System.Logger LOG = System.getLogger("cn.managame.runtime");
    private static final long QUEUE_WARNING_INTERVAL = TimeUnit.SECONDS.toNanos(5);
    private final Map<Integer, RouteDomain> domains;
    private final List<Meter> meters = new ArrayList<>();
    private final BiConsumer<? super Context, ? super Throwable> errorHandler;
    private final TaskInterceptor[] interceptors;
    private final long slowNanos, slowQueueNanos;
    private volatile boolean shutdown;
    /** Set when a task is handed on or finishes during shutdown, so scanning {@code pending()} cannot miss work in motion. */
    private volatile boolean movedDuringShutdown;

    private GameRuntime(Builder b) {
        slowNanos = b.slowTask == null ? 0 : b.slowTask.toNanos();
        slowQueueNanos = b.slowQueue == null ? 0 : b.slowQueue.toNanos();
        errorHandler = b.errorHandler;
        interceptors = b.interceptors.toArray(TaskInterceptor[]::new);
        try {
            Map<Integer, RouteDomain> built = new HashMap<>();
            b.domains.forEach((id, executor) -> built.put(id, new RouteDomain(id, executor, b.businessIdDomains.contains(id), b.metrics)));
            domains = Map.copyOf(built);
            LOG.log(Level.INFO, () -> "Game runtime started; domains " + new TreeMap<>(domains)
                    + (interceptors.length == 0 ? "" : "; " + interceptors.length + " task interceptors"));
        } catch (RuntimeException | Error failure) {
            closeMeters(failure);
            throw failure;
        }
    }

    public static Builder builder() { return new Builder(); }

    /** IllegalArgumentException for an unregistered domain; entries call it as they register a method, so it fails at startup. */
    public void checkDomain(int domain) { requireDomain(domain); }

    /** Validates a task destination before scheduling it. An unknown domain or a zero key throws IllegalArgumentException. */
    public void checkRoute(int domain, long routeKey) {
        requireDomain(domain);
        checkKey(routeKey);
    }

    private static void checkKey(long routeKey) {
        if (routeKey == 0) throw new IllegalArgumentException("A task requires a nonzero routeKey");
    }

    /** Whether handlers without an explicit key use the source's business id. An unknown domain is rejected. */
    public boolean routesByBusinessId(int domain) { return requireDomain(domain).byBusinessId; }

    private RouteDomain requireDomain(int domain) {
        RouteDomain target = domains.get(domain);
        if (target == null) throw new IllegalArgumentException("Unknown domain " + domain);
        return target;
    }

    /**
     * Queues {@code task} on the route of {@code context} and returns; the task later runs with the context as
     * {@link Context#current()}. It is also how work comes back from another route, such as a visit to another player's:
     * execute with the context to continue on, the task's own or its request. What a task began outside the runtime,
     * such as a call to another server, comes back through the task's {@link #continuation()} instead.
     * Throws GameRuntimeException with RUNTIME_CLOSED after shutdown (ROUTE_EXECUTOR_CLOSED when the domain's executor
     * refuses a task given while it shuts down) or ROUTE_EXECUTOR_OVERLOADED when the domain's executor is full; the
     * task then never runs, its {@link GameTask#refused} does, and a RequestContext is first failed with that code, so a
     * request is answered whether its task was accepted or not. A request whose task throws is failed with
     * RUNTIME_EXECUTION_ERROR. An unregistered domain or a zero route key throws IllegalArgumentException.
     * <p>
     * Refusing is for what comes in from outside. Called from a game task, this takes the work past every limit on load
     * and during shutdown, so that what was accepted finishes what it began, such as the second step of a trade. Any
     * other caller is an entry, as a task's context does not travel with it: a callback that brings a task the result
     * of what it began goes on through the task's {@link #continuation()}, which no load refuses, and what has already
     * happened outside and has no second try, such as a connection closing, through {@link #handOn(Context, GameTask)}.
     * <p>
     * The runtime counts no task in flight: each domain's executor knows its own work, and shutdown waits for them to
     * have none. Close the entries that hand it work (servers, RPC, timers and the like) first, so nothing races with
     * shutdown.
     */
    public <C extends Context> void execute(C context, GameTask<? super C> task) { execute(context, task, false); }

    /**
     * Queues {@code task} on the route of {@code context} however full that route is, and returns: for what has already
     * happened outside the runtime and has no second try, such as a player's connection closing or another server
     * disconnecting, whose clearing up must run. Refusing it would not undo what happened, only leave what the route
     * keeps out of step with it; a timer due once passes the limits on load for the same reason.
     * <p>
     * It is refused only once the runtime is shut down, with RUNTIME_CLOSED and as {@link #execute(Context, GameTask)}
     * refuses a task: close what brings such things, the servers and the RPC node, before the runtime, and all of them
     * get in. It is not for requests: what a source can send again or slow down goes through execute, whose refusals
     * keep a route from filling without bound. What comes through here is bounded by what causes it, as a connection
     * closes once.
     */
    public <C extends Context> void handOn(C context, GameTask<? super C> task) { execute(context, task, true); }

    private <C extends Context> void execute(C context, GameTask<? super C> task, boolean pastLimits) {
        Objects.requireNonNull(task, "task");
        try {
            submit(context, task, pastLimits);
        } catch (RuntimeException notAccepted) {
            try {
                task.refused(context);
            } catch (Throwable failure) {
                joined(notAccepted, failure);
            }
            throw notAccepted;
        }
    }

    /**
     * Prepares a call to another route. Submit it in this task with {@link RouteCall#then(Consumer)}
     * or {@link RouteCall#then(Consumer, Consumer)} to handle a target exception on the calling route.
     * The first {@link GameTask} calls {@code task} with the key on {@code GameContext.of(domain, routeKey)}.
     * The second delivers the result or the requested failure callback on the calling task's route.
     *
     * <pre>{@code
     * // Player 1001 asks for player 1002's level.
     * runtime.call(PLAYER, 1002L, playerService::getLevel)
     *        .then(request::reply);
     * }</pre>
     *
     * Use {@link #call(Context, Callable, Consumer)} to supply a context with business identity or metadata.
     *
     * @throws IllegalStateException outside a game task
     * @throws IllegalArgumentException for an unregistered domain or a zero key, leaving the caller free to answer
     */
    public <R> RouteCall<R> call(int domain, long routeKey, LongFunction<R> task) {
        Objects.requireNonNull(task, "task");
        Context back = Context.current();
        checkRoute(domain, routeKey);
        return new RouteCall<>(back, GameContext.of(domain, routeKey), task);
    }

    /** A call prepared and submitted in the same game task. */
    public final class RouteCall<R> {
        private final Context back;
        private final GameContext target;
        private LongFunction<R> task;

        private RouteCall(Context back, GameContext target, LongFunction<R> task) {
            this.back = back;
            this.target = target;
            this.task = task;
        }

        /**
         * Queues the call and returns immediately. Its result goes to {@code onResult} on the original route, with
         * the ordering and failure handling of {@link GameRuntime#call(Context, Callable, Consumer)}.
         *
         * @throws IllegalStateException outside the original context or if already submitted
         */
        public void then(Consumer<? super R> onResult) {
            submit(onResult, null);
        }

        /**
         * Queues the call once. A normal return, including null, goes to {@code onResult}. If the target
         * function throws, {@code onFailure} receives the original exception and takes responsibility for
         * answering the request. Either callback runs as a task on the caller's route with its original context.
         * The target exception still reaches its interceptors and the runtime's error handler. If queuing
         * the failure callback throws, that exception is suppressed on the target exception.
         * An interceptor refusing the target skips both callbacks. A callback's own failure follows normal
         * task error handling.
         *
         * @throws IllegalStateException outside the original context or if already submitted
         * @throws NullPointerException if either callback is null
         */
        public void then(Consumer<? super R> onResult, Consumer<? super Throwable> onFailure) {
            submit(onResult, Objects.requireNonNull(onFailure, "onFailure"));
        }

        private void submit(Consumer<? super R> onResult, Consumer<? super Throwable> onFailure) {
            Objects.requireNonNull(onResult, "onResult");
            if (Context.current() != back) throw new IllegalStateException("Submit the call in its original context");
            LongFunction<R> task = this.task;
            if (task == null) throw new IllegalStateException("Call already submitted");
            this.task = null;
            execute(target, new Call<R>(back, onResult, onFailure) {
                @Override R invoke(Context context) { return task.apply(context.routeKey()); }
            });
        }
    }

    /**
     * Runs {@code task} on the target route and passes its result to {@code onResult} back on the calling route.
     * The original task's context is {@link Context#current()} again in the callback.
     *
     * <pre>{@code
     * GameContext target = GameContext.of(PLAYER, 1002L);
     * runtime.call(target, () -> playerService.getLevel(target.routeKey()), request::reply);
     * }</pre>
     *
     * Neither step waits for the other, so it works alike on every executor and two routes calling each other cannot
     * deadlock. Other tasks of this route may run between the steps, so {@code onResult} goes by the state as it is by then.
     * Both steps are handed on from a game task, so neither is refused for load or shutdown. When {@code task} throws or
     * an interceptor refuses it, {@code onResult} does not run and a request of the calling task fails with
     * RUNTIME_EXECUTION_ERROR. Exceptions go to the error handler. If sending that failure also throws, its
     * exception is suppressed on the original cause. Each step counts in the domain where it runs.
     *
     * @throws IllegalStateException outside a game task
     * @throws IllegalArgumentException for an unregistered target domain or a zero key, leaving the caller free to answer
     */
    public <R> void call(Context target, Callable<R> task, Consumer<? super R> onResult) {
        Objects.requireNonNull(task, "task");
        Objects.requireNonNull(onResult, "onResult");
        Context back = Context.current();
        checkRoute(target.domain(), target.routeKey());
        execute(target, new Call<R>(back, onResult, null) {
            @Override R invoke(Context context) throws Exception { return task.call(); }
        });
    }

    /** Both forms are the target task itself, with no adapter capturing the route key. */
    private abstract class Call<R> implements GameTask<Context> {
        private final Context back;
        private final Consumer<? super R> onResult;
        private final Consumer<? super Throwable> onFailure;

        Call(Context back, Consumer<? super R> onResult, Consumer<? super Throwable> onFailure) {
            this.back = back;
            this.onResult = onResult;
            this.onFailure = onFailure;
        }

        abstract R invoke(Context context) throws Exception;

        @Override public void run(Context context) throws Exception {
            R result;
            try {
                result = invoke(context);
            } catch (Throwable cause) {
                try {
                    if (onFailure == null) failRequest(back);
                    else deliver(onFailure, cause);
                } catch (Throwable delivery) {
                    joined(cause, delivery);
                }
                throw cause;
            }
            deliver(onResult, result);
        }

        private <T> void deliver(Consumer<? super T> callback, T value) {
            execute(back, _ -> callback.accept(value));
        }

        @Override public void refused(Context context) { failRequest(back); }
    }

    /**
     * The way back to the route of the task calling this, for what the task begins outside the runtime and whose result
     * comes on another thread, such as a call to another server: whatever brings the result hands the rest of the work
     * to it, from any thread, and no load refuses that. See {@link Continuation}.
     *
     * @throws IllegalStateException outside a game task
     */
    public Continuation continuation() { return new Continuation(this, Context.current()); }

    private static void failRequest(Context context) {
        if (context instanceof RequestContext request) request.fail(RUNTIME_EXECUTION_ERROR);
    }

    private static void failRequest(Context context, Throwable cause) {
        try {
            failRequest(context);
        } catch (Throwable error) {
            joined(cause, error);
        }
    }

    /** Records a timer firing skipped on its wheel before submission. Not API. */
    public void timerSkipped(int domain) { timerSkipped(domain, 1); }

    /** Records whole periods missed by a late wheel in a single counter update. Not API. */
    public void timerSkipped(int domain, long amount) { count(domains.get(domain).timerSkipped, amount); }

    /** {@code pastLimits} takes the work past the executor's limits on load, as a game task's own always is. */
    private <C extends Context> void submit(C context, GameTask<? super C> task, boolean pastLimits) {
        Objects.requireNonNull(context, "context");
        RouteDomain domain = requireDomain(context.domain());
        long key = context.routeKey();
        checkKey(key);
        RouteExecutor executor = domain.executor;
        try {
            if (shutdown && !CURRENT.isBound()) throw new GameRuntimeException(RUNTIME_CLOSED, "the runtime is shut down");
            Runnable work = domain.bind(context, task);
            if (pastLimits || CURRENT.isBound()) executor.handOn(key, work);
            else executor.execute(key, work);
            if (shutdown) movedDuringShutdown = true;
        } catch (GameRuntimeException refused) {
            throw refuse(domain, context, refused);
        }
    }

    /** Counts the refusal and fails a refused request with its code, which is then thrown. */
    private static GameRuntimeException refuse(RouteDomain domain, Context context, GameRuntimeException refusal) {
        count(domain.refused);
        LOG.log(Level.DEBUG, () -> "Refused a task of domain " + context.domain() + ", route key " + context.routeKey() + ": "
                + FrameworkErrorCodes.describe(refusal.errorCode()));
        if (context instanceof RequestContext request) {
            try {
                request.fail(refusal.errorCode());
            } catch (Throwable e) {
                joined(refusal, e);
            }
        }
        return refusal;
    }

    private <C extends Context> void run(RouteDomain domain, C context, GameTask<? super C> task) {
        try {
            ScopedValue.where(CURRENT, context).call(() -> {
                if (interceptors.length == 0) task.run(context);
                else intercept(context, task);
                return null;
            });
        } catch (Throwable cause) {
            // Still on the worker, but failure callbacks are outside the game task and its admission privileges.
            ScopedValue.where(REPORTING_FAILURE, this).run(() -> reportFailure(domain, context, cause));
        } finally {
            if (domain.executed != null) count(domain.executed);
            if (shutdown) movedDuringShutdown = true;
        }
    }

    private void reportFailure(RouteDomain domain, Context context, Throwable cause) {
        count(domain.failed);
        failRequest(context, cause);
        try {
            errorHandler.accept(context, cause);
        } catch (Throwable error) {
            joined(error, cause);
            LOG.log(Level.ERROR, "Game task error handler failed", error);
        }
    }

    /**
     * The befores in order, the task unless one refused it, then the after of each before that returned true, in reverse,
     * and last the refused of a task that did not run. All of them run whatever one throws.
     */
    private <C extends Context> void intercept(C context, GameTask<? super C> task) throws Exception {
        // A timeout cancelled while queued must not let an interceptor answer its request.
        if (task instanceof Scheduled timer && timer.isDone()) return;
        int entered = 0;
        Throwable failure = null;
        try {
            while (entered < interceptors.length && interceptors[entered].before(context)) entered++;
            if (entered == interceptors.length) task.run(context);
            else refused(context);
        } catch (Exception | Error e) {
            failure = e;
        }
        Throwable thrown = failure;
        for (int i = entered - 1; i >= 0; i--) {
            try {
                interceptors[i].after(context, failure);
            } catch (Exception | Error e) {
                thrown = joined(thrown, e);
            }
        }
        if (entered < interceptors.length) {
            try {
                task.refused(context);
            } catch (Exception | Error e) {
                thrown = joined(thrown, e);
            }
        }
        if (thrown instanceof Error error) throw error;
        if (thrown != null) throw (Exception) thrown;
    }

    private static Throwable joined(Throwable first, Throwable next) {
        if (first == null) return next;
        if (first != next) first.addSuppressed(next);
        return first;
    }

    /** A backend failure must not interrupt an answer, refusal or the next task on this route. */
    private static void count(Counter counter) { count(counter, 1); }

    private static void count(Counter counter, long amount) {
        try {
            counter.increment(amount);
        } catch (Throwable failure) {
            LOG.log(Level.ERROR, "Runtime counter update failed", failure);
        }
    }

    /** An interceptor refused the task; fail does nothing if it answered the request, as it should. */
    private static void refused(Context context) {
        LOG.log(Level.DEBUG, () -> "An interceptor refused a task of domain " + context.domain() + ", route key " + context.routeKey());
        if (context instanceof RequestContext request) request.fail(RUNTIME_EXECUTION_ERROR);
    }

    /**
     * Refuses tasks from outside; accepted ones still run and may hand work on, and the executors shut down once none is
     * left. Returns without waiting for tasks. Concurrent calls start just one shutdown.
     */
    public synchronized void shutdown() {
        if (shutdown) return;
        shutdown = true;
        LOG.log(Level.INFO, "Game runtime shutting down; accepted tasks still run");
        Thread.ofVirtual().inheritInheritableThreadLocals(false).name("game-runtime-shutdown").start(this::shutDownExecutorsWhenIdle);
    }

    /**
     * A task hands on before it ends, so work moving between domains or route queues can slip past a look at
     * {@link RouteExecutor#pending()} only while tasks are still being handed on or finishing. Two quiet looks a
     * millisecond apart, with nothing handed on or finished meanwhile, leave none in motion.
     */
    private void shutDownExecutorsWhenIdle() {
        try {
            movedDuringShutdown = false;
            for (int quiet = 0; quiet < 2;) {
                if (idle() && !movedDuringShutdown) {
                    quiet++;
                } else {
                    movedDuringShutdown = false;
                    quiet = 0;
                }
                if (quiet < 2) Thread.sleep(1);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        domains.values().forEach(domain -> domain.executor.shutdown());
    }

    private boolean idle() {
        for (RouteDomain domain : domains.values()) if (domain.pending.hasPending()) return false;
        return true;
    }

    public boolean isShutdown() { return shutdown; }

    /** Whether shut down with every accepted task finished. */
    public boolean isTerminated() {
        try {
            return awaitTermination(Duration.ZERO);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Waits for accepted tasks after shutdown, each domain's executor finishing its own; false when the timeout elapsed
     * first, or before shutdown. After shutdown a positive timeout from a game task or its failure callbacks
     * throws IllegalStateException. A zero timeout always permits a status check.
     */
    public boolean awaitTermination(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        if (!shutdown) return false;
        if (timeout.isPositive()) checkCanWait();
        for (RouteDomain domain : domains.values())
            if (!domain.executor.awaitTermination(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) return false;
        return true;
    }

    private void checkCanWait() {
        if (CURRENT.isBound() || REPORTING_FAILURE.isBound() && REPORTING_FAILURE.get() == this)
            throw new IllegalStateException("Cannot wait for the runtime from a task or its failure callbacks");
    }

    /**
     * Shuts down and waits for every accepted task to finish. Throws IllegalStateException from a game task
     * or while reporting its failure, since the worker would wait for itself. Use {@link #shutdown()} there.
     * Closes all registered meters, then rethrows the first cleanup failure with any others suppressed.
     */
    @Override public void close() {
        checkCanWait();
        shutdown();
        boolean interrupted = false;
        for (;;) {
            try {
                if (awaitTermination(Duration.ofDays(1))) break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        Throwable failure = closeMeters(null);
        if (failure instanceof Error error) throw error;
        if (failure != null) throw (RuntimeException) failure;
        LOG.log(Level.INFO, "Game runtime closed; every accepted task finished");
    }

    private Throwable closeMeters(Throwable failure) {
        for (Meter meter : meters) {
            try {
                meter.close();
            } catch (RuntimeException | Error e) {
                failure = joined(failure, e);
            }
        }
        return failure;
    }

    /** The queue and counters are bound together at startup. A task only needs its domain, context and code. */
    private final class RouteDomain {
        final RouteExecutor executor;
        final boolean byBusinessId;
        final PendingTasks pending;
        final Counter executed, failed, refused, timerSkipped;
        final AtomicLong lastQueueWarning = slowQueueNanos == 0 ? null : new AtomicLong(System.nanoTime() - QUEUE_WARNING_INTERVAL);

        RouteDomain(int domain, RouteExecutor executor, boolean byBusinessId, Metrics metrics) {
            this.executor = executor;
            this.byBusinessId = byBusinessId;
            pending = new PendingTasks(executor);
            String id = String.valueOf(domain);
            LongSupplier completed = executor.completedTasks();
            if (completed == null) {
                executed = metrics.counter("managame.runtime.tasks.executed", "domain", id);
            } else {
                executed = null;
                meters.add(metrics.counter("managame.runtime.tasks.executed", completed, "domain", id));
            }
            failed = metrics.counter("managame.runtime.tasks.failed", "domain", id);
            refused = metrics.counter("managame.runtime.tasks.refused", "domain", id);
            timerSkipped = metrics.counter("managame.runtime.timer.skipped", "domain", id);
            meters.add(metrics.gauge("managame.runtime.tasks.pending", pending::total, "domain", id));
            meters.add(metrics.gauge("managame.runtime.routes.max_pending", pending::maximum, "domain", id));
        }

        <C extends Context> Runnable bind(C context, GameTask<? super C> task) {
            if (slowNanos == 0 && slowQueueNanos == 0) return () -> run(this, context, task);
            long submitted = System.nanoTime();
            return () -> {
                long started = System.nanoTime();
                long wait = started - submitted;
                if (slowQueueNanos != 0 && wait >= slowQueueNanos && warnQueue(started)) {
                    LOG.log(Level.WARNING, "Slow queue" + timings(context, wait));
                    if (slowNanos != 0) started = System.nanoTime();
                }
                run(this, context, task);
                if (slowNanos == 0) return;
                long ran = System.nanoTime() - started;
                if (ran >= slowNanos) LOG.log(Level.WARNING, "Slow task" + timings(context, wait)
                        + ", run=" + TimeUnit.NANOSECONDS.toMillis(ran) + "ms");
            };
        }

        private boolean warnQueue(long now) {
            long last = lastQueueWarning.get();
            return now - last >= QUEUE_WARNING_INTERVAL && lastQueueWarning.compareAndSet(last, now);
        }

        private static String timings(Context context, long wait) {
            return "; domain=" + context.domain() + ", routeKey=" + context.routeKey() + ", businessType=" + context.businessType()
                    + ", businessId=" + context.businessId() + ", wait=" + TimeUnit.NANOSECONDS.toMillis(wait) + "ms";
        }

        @Override public String toString() { return executor.toString(); }
    }

    public static final class Builder {
        private final Map<Integer, RouteExecutor> domains = new HashMap<>();
        private final Set<Integer> businessIdDomains = new HashSet<>();
        private final List<TaskInterceptor> interceptors = new ArrayList<>();
        private Metrics metrics = Metrics.noop();
        private Duration slowTask, slowQueue;
        private BiConsumer<? super Context, ? super Throwable> errorHandler = (context, cause) ->
                LOG.log(Level.ERROR, "Game task failed; domain=" + context.domain() + ", routeKey=" + context.routeKey()
                        + ", businessType=" + context.businessType() + ", businessId=" + context.businessId(), cause);

        private Builder() {}

        /** Registers a domain and its executor. An executor serves one domain only. Handlers choose their route keys. */
        public Builder domain(int domain, RouteExecutor executor) {
            Objects.requireNonNull(executor, "executor");
            if (domains.containsKey(domain)) throw new IllegalArgumentException("Duplicate domain " + domain);
            for (var entry : domains.entrySet())
                if (entry.getValue() == executor)
                    throw new IllegalArgumentException("The executor already serves domain " + entry.getKey());
            domains.put(domain, executor);
            return this;
        }

        /**
         * Adds domains where handlers with no explicit route key use the source's business id. All other handlers
         * must declare a message member or a fixed key. The domains must be registered by build time.
         */
        public Builder businessIdDomains(Collection<Integer> domains) {
            for (Integer domain : domains) businessIdDomains.add(Objects.requireNonNull(domain, "domain"));
            return this;
        }

        /**
         * Adds interceptors around every task, whichever entry gave it; their before methods run in the order they were
         * added. See {@link TaskInterceptor}.
         */
        public Builder intercept(Collection<? extends TaskInterceptor> interceptors) {
            for (TaskInterceptor interceptor : interceptors) this.interceptors.add(Objects.requireNonNull(interceptor, "interceptor"));
            return this;
        }

        /**
         * Receives what a task throws, logged by default. Runs on the worker after the task's context is unbound.
         * It may call {@link GameRuntime#shutdown()} but cannot call {@link GameRuntime#close()}.
         */
        public Builder errorHandler(BiConsumer<? super Context, ? super Throwable> handler) {
            errorHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Reports executions, exceptions, refusals, pending tasks and skipped timer firings by domain.
         * Metrics never time tasks. Defaults to {@link Metrics#noop()}.
         * If building the runtime fails, it closes all meters registered so far and suppresses any
         * cleanup failures on the original exception.
         */
        public Builder metrics(Metrics metrics) {
            this.metrics = Objects.requireNonNull(metrics, "metrics");
            return this;
        }

        /**
         * Logs a warning for each task that runs for {@code threshold} or longer, with its route, business identity and wait time;
         * none by default. Enabling this reads the clock at submission, start and finish, independently of metrics.
         */
        public Builder slowTask(Duration threshold) {
            if (threshold.toNanos() <= 0) throw new IllegalArgumentException("The slow task threshold must be positive");
            slowTask = threshold;
            return this;
        }

        /**
         * Warns when a task starts after waiting at least {@code threshold}, at most once per domain every five
         * seconds. Disabled by default. Reads the clock at submission and start, independently of {@link #slowTask}.
         */
        public Builder slowQueue(Duration threshold) {
            if (threshold.toNanos() <= 0) throw new IllegalArgumentException("The slow queue threshold must be positive");
            slowQueue = threshold;
            return this;
        }

        public GameRuntime build() {
            if (domains.isEmpty()) throw new IllegalStateException("At least one domain is required");
            for (int domain : businessIdDomains)
                if (!domains.containsKey(domain)) throw new IllegalArgumentException("Unknown business id domain " + domain);
            return new GameRuntime(this);
        }
    }
}
