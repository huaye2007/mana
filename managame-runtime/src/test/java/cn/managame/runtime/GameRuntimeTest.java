package cn.managame.runtime;

import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_OVERLOADED;
import static cn.managame.FrameworkErrorCodes.RUNTIME_CLOSED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.runtime.executor.RouteExecutor;
import cn.managame.runtime.executor.RouteExecutors;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class GameRuntimeTest {
    private static final int PLAYER = 1, WORLD = 2;
    private static final byte PLAYER_ID = 1;

    static Stream<Arguments> executors() {
        return Stream.of(
                Arguments.of("virtualThreads", (Supplier<RouteExecutor>) RouteExecutors::virtualThreads),
                Arguments.of("striped", (Supplier<RouteExecutor>) () -> RouteExecutors.striped(4)));
    }

    /** Room for one task waiting. */
    static Stream<Arguments> limited() {
        return Stream.of(
                Arguments.of("virtualThreads", (Supplier<RouteExecutor>) () -> RouteExecutors.virtualThreads(1, Duration.ofSeconds(60))),
                Arguments.of("striped", (Supplier<RouteExecutor>) () -> RouteExecutors.striped(2, 1)));
    }

    private static GameRuntime runtime(Supplier<RouteExecutor> executor) {
        return GameRuntime.builder().domain(PLAYER, executor.get()).domain(WORLD, executor.get()).build();
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void sameRouteRunsOneAtATimeInSubmissionOrder(String name, Supplier<RouteExecutor> executor) throws Exception {
        int submitters = 4, perSubmitter = 1000;
        AtomicInteger running = new AtomicInteger(), overlaps = new AtomicInteger();
        List<int[]> ran = new CopyOnWriteArrayList<>();
        try (GameRuntime runtime = runtime(executor)) {
            List<Thread> threads = new ArrayList<>();
            for (int s = 0; s < submitters; s++) {
                int submitter = s;
                threads.add(Thread.ofPlatform().start(() -> {
                    for (int i = 0; i < perSubmitter; i++) {
                        int sequence = i;
                        runtime.execute(GameContext.of(PLAYER, 7), context -> {
                            if (running.incrementAndGet() != 1) overlaps.incrementAndGet();
                            ran.add(new int[] {submitter, sequence});
                            running.decrementAndGet();
                        });
                    }
                }));
            }
            for (Thread thread : threads) thread.join();
        }
        assertEquals(0, overlaps.get(), "tasks of one route never overlap");
        assertEquals(submitters * perSubmitter, ran.size());
        int[] last = new int[submitters];
        java.util.Arrays.fill(last, -1);
        for (int[] task : ran) {
            assertTrue(task[1] > last[task[0]], "each submitter's tasks run in its submission order");
            last[task[0]] = task[1];
        }
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void aTaskCannotInterruptTheNextTaskOnItsRoute(String name, Supplier<RouteExecutor> executor) throws Exception {
        BlockingQueue<Boolean> interrupted = new LinkedBlockingQueue<>();
        try (GameRuntime runtime = runtime(executor)) {
            runtime.execute(GameContext.of(PLAYER, 7), context -> {
                runtime.execute(GameContext.of(PLAYER, 7), next -> interrupted.add(Thread.currentThread().isInterrupted()));
                Thread.currentThread().interrupt();
            });
            assertEquals(Boolean.FALSE, interrupted.poll(5, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void otherRouteKeysAndDomainsAreNotBlocked(String name, Supplier<RouteExecutor> executor) throws Exception {
        CountDownLatch release = new CountDownLatch(1), otherKey = new CountDownLatch(1), otherDomain = new CountDownLatch(1);
        try (GameRuntime runtime = runtime(executor)) {
            runtime.execute(GameContext.of(PLAYER, 1), context -> release.await());
            runtime.execute(GameContext.of(PLAYER, 2), context -> otherKey.countDown());
            runtime.execute(GameContext.of(WORLD, 1), context -> otherDomain.countDown());
            assertTrue(otherKey.await(5, TimeUnit.SECONDS), "a blocked key does not hold up another key");
            assertTrue(otherDomain.await(5, TimeUnit.SECONDS), "a blocked key does not hold up another domain");
            release.countDown();
        }
    }

    @Test void theContextIsCurrentOnlyWhileItsTaskRuns() throws Exception {
        BlockingQueue<Object> seen = new LinkedBlockingQueue<>();
        GameContext context = GameContext.of(PLAYER, 9, PLAYER_ID, 9);
        try (GameRuntime runtime = runtime(RouteExecutors::virtualThreads)) {
            runtime.execute(context, task -> seen.add(Context.current()));
            assertSame(context, seen.poll(5, TimeUnit.SECONDS));
        }
        assertThrows(IllegalStateException.class, Context::current);
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void workersBindTheTaskContextWithoutInheritingCallerLocals(String name, Supplier<RouteExecutor> executor) throws Exception {
        record Seen(Context context, String inherited) {}
        BlockingQueue<Seen> seen = new LinkedBlockingQueue<>();
        GameContext player = GameContext.of(PLAYER, 7);
        var local = new InheritableThreadLocal<String>();
        local.set("caller");
        try (GameRuntime runtime = runtime(executor)) {
            runtime.execute(player, task -> seen.add(new Seen(Context.current(), local.get())));
            assertEquals(new Seen(player, null), seen.poll(5, TimeUnit.SECONDS));
        } finally {
            local.remove();
        }
    }

    @Test void exceptionsGoToTheErrorHandlerAndLaterTasksStillRun() throws Exception {
        BlockingQueue<Object> errors = new LinkedBlockingQueue<>();
        CountDownLatch later = new CountDownLatch(1);
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads())
                .errorHandler((context, cause) -> errors.add(context.routeKey() + ":" + cause.getMessage())).build()) {
            runtime.execute(GameContext.of(PLAYER, 3), context -> { throw new IllegalStateException("boom"); });
            runtime.execute(GameContext.of(PLAYER, 3), context -> later.countDown());
            assertEquals("3:boom", errors.poll(5, TimeUnit.SECONDS));
            assertTrue(later.await(5, TimeUnit.SECONDS));
        }
    }

    @Test void rethrowingTheOriginalFailureCannotStopTheRoute() throws Exception {
        IllegalStateException original = new IllegalStateException("boom");
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        TaskInterceptor rethrow = new TaskInterceptor() {
            @Override public void after(Context context, Throwable failure) {
                if (failure != null) throw (RuntimeException) failure;
            }
        };
        GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads())
                .intercept(List.of(rethrow)).errorHandler((context, cause) -> {
                    errors.add(cause);
                    throw (RuntimeException) cause;
                }).build();
        GameContext player = GameContext.of(PLAYER, 1);
        CountDownLatch next = new CountDownLatch(1);
        runtime.execute(player, context -> { throw original; });
        runtime.execute(player, context -> next.countDown());
        runtime.shutdown();
        assertTrue(runtime.awaitTermination(Duration.ofSeconds(5)));
        assertEquals(List.of(original), errors);
        assertEquals(0, next.getCount());
        runtime.close();
    }

    @Test void aFullKeyRefusesTasks() throws Exception {
        CountDownLatch release = new CountDownLatch(1), started = new CountDownLatch(1);
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads(2, Duration.ofSeconds(60))).build()) {
            runtime.execute(GameContext.of(PLAYER, 5), context -> { started.countDown(); release.await(); });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            runtime.execute(GameContext.of(PLAYER, 5), context -> {});
            runtime.execute(GameContext.of(PLAYER, 5), context -> {});
            GameRuntimeException full = assertThrows(GameRuntimeException.class,
                    () -> runtime.execute(GameContext.of(PLAYER, 5), context -> {}));
            assertEquals(ROUTE_EXECUTOR_OVERLOADED, full.errorCode());
            runtime.execute(GameContext.of(PLAYER, 6), context -> {}); // the limit is per key
            release.countDown();
        }
    }

    @Test void aFullStripeRefusesTasks() throws Exception {
        CountDownLatch release = new CountDownLatch(1), started = new CountDownLatch(1);
        try (GameRuntime runtime = GameRuntime.builder().domain(WORLD, RouteExecutors.striped(1, 1)).build()) {
            runtime.execute(GameContext.of(WORLD, 1), context -> { started.countDown(); release.await(); });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            runtime.execute(GameContext.of(WORLD, 1), context -> {});
            assertEquals(ROUTE_EXECUTOR_OVERLOADED, assertThrows(GameRuntimeException.class,
                    () -> runtime.execute(GameContext.of(WORLD, 2), context -> {})).errorCode());
            release.countDown();
        }
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void shutdownRefusesNewTasksAndFinishesAcceptedOnes(String name, Supplier<RouteExecutor> executor) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger ran = new AtomicInteger();
        GameRuntime runtime = runtime(executor);
        runtime.execute(GameContext.of(PLAYER, 1), context -> { release.await(); ran.incrementAndGet(); });
        for (int i = 0; i < 10; i++) runtime.execute(GameContext.of(PLAYER, 1), context -> ran.incrementAndGet());

        runtime.shutdown();
        assertEquals(RUNTIME_CLOSED, assertThrows(GameRuntimeException.class,
                () -> runtime.execute(GameContext.of(PLAYER, 2), context -> {})).errorCode());
        assertFalse(runtime.awaitTermination(Duration.ofMillis(100)), "accepted tasks are still running");

        release.countDown();
        assertTrue(runtime.awaitTermination(Duration.ofSeconds(5)));
        assertEquals(11, ran.get());
        assertTrue(runtime.isTerminated());
        runtime.close();
    }

    @Test void concurrentShutdownStopsTheExecutorOnce() throws Exception {
        AtomicInteger shutdowns = new AtomicInteger();
        RouteExecutor executor = new RouteExecutor() {
            final RouteExecutor worker = RouteExecutors.striped(1);
            @Override public void execute(long key, Runnable task) { worker.execute(key, task); }
            @Override public long pending() { return worker.pending(); }
            @Override public void shutdown() { shutdowns.incrementAndGet(); worker.shutdown(); }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
                return worker.awaitTermination(timeout, unit);
            }
        };
        CyclicBarrier start = new CyclicBarrier(8);
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, executor).build();
             var callers = Executors.newFixedThreadPool(start.getParties())) {
            List<Future<?>> calls = new ArrayList<>();
            for (int i = 0; i < start.getParties(); i++) calls.add(callers.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                runtime.shutdown();
                return null;
            }));
            for (Future<?> call : calls) call.get(5, TimeUnit.SECONDS);
            assertTrue(runtime.awaitTermination(Duration.ofSeconds(5)));
        }
        assertEquals(1, shutdowns.get());
    }

    @ParameterizedTest(name = "{0}") @MethodSource("limited")
    void aFullRouteRefusesAnEntryButNotATaskHandingWorkOn(String name, Supplier<RouteExecutor> executor) throws Exception {
        CountDownLatch release = new CountDownLatch(1), started = new CountDownLatch(1), handedOn = new CountDownLatch(1);
        List<String> ran = new CopyOnWriteArrayList<>();
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, executor.get()).build()) {
            runtime.execute(GameContext.of(PLAYER, 1), context -> { started.countDown(); release.await(); });
            assertTrue(started.await(5, TimeUnit.SECONDS));
            runtime.execute(GameContext.of(PLAYER, 1), context -> ran.add("waiting"));
            assertEquals(ROUTE_EXECUTOR_OVERLOADED, assertThrows(GameRuntimeException.class,
                    () -> runtime.execute(GameContext.of(PLAYER, 1), context -> ran.add("refused"))).errorCode());
            runtime.execute(GameContext.of(PLAYER, 2), context -> {     // as the second step of a trade
                runtime.execute(GameContext.of(PLAYER, 1), back -> ran.add("handed on"));
                handedOn.countDown();
            });
            assertTrue(handedOn.await(5, TimeUnit.SECONDS));
            release.countDown();
        }
        assertEquals(List.of("waiting", "handed on"), ran);
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void workHandedOnDuringShutdownRunsAcrossDomains(String name, Supplier<RouteExecutor> executor) throws Exception {
        int hops = 2000;
        CountDownLatch release = new CountDownLatch(1), started = new CountDownLatch(1);
        AtomicInteger ran = new AtomicInteger();
        BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        GameRuntime[] runtime = new GameRuntime[1];
        class Hop implements GameTask<GameContext> {
            private final int left;

            Hop(int left) { this.left = left; }

            @Override public void run(GameContext context) {
                ran.incrementAndGet();
                if (left > 0) runtime[0].execute(GameContext.of(left % 2 == 0 ? PLAYER : WORLD, left), new Hop(left - 1));
            }
        }
        runtime[0] = GameRuntime.builder().domain(PLAYER, executor.get()).domain(WORLD, executor.get())
                .errorHandler((context, cause) -> errors.add(cause)).build();
        runtime[0].execute(GameContext.of(PLAYER, hops + 1), context -> {
            started.countDown();
            release.await();
            new Hop(hops).run(context);
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        runtime[0].shutdown();
        assertEquals(RUNTIME_CLOSED, assertThrows(GameRuntimeException.class,
                () -> runtime[0].execute(GameContext.of(PLAYER, 1), context -> {})).errorCode());
        assertFalse(runtime[0].awaitTermination(Duration.ofMillis(50)), "a task still runs, and may hand work on");
        release.countDown();
        runtime[0].close();
        assertEquals(hops + 1, ran.get());
        assertTrue(errors.isEmpty(), () -> "refused on the way: " + errors);
        assertTrue(runtime[0].isTerminated());
    }

    /** A task holding something, which says what became of it. */
    private record Holding(List<String> trace, String name) implements GameTask<Context> {
        @Override public void run(Context context) { trace.add(name + " ran"); }
        @Override public void refused(Context context) { trace.add(name + " refused"); }
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void aZeroKeyIsOnlyValidOnAnUnroutedSource(String name, Supplier<RouteExecutor> executor) {
        GameContext source = GameContext.of(PLAYER, 0, PLAYER_ID, 1001);
        List<String> trace = new CopyOnWriteArrayList<>();
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, executor.get()).build()) {
            assertThrows(IllegalArgumentException.class, () -> runtime.execute(source, new Holding(trace, "entry")));
            assertThrows(IllegalArgumentException.class, () -> runtime.handOn(source, new Holding(trace, "handoff")));
            runtime.execute(GameContext.of(PLAYER, -1), new Holding(trace, "negative"));
        }
        assertEquals(List.of("entry refused", "handoff refused", "negative ran"), trace);
    }

    @Test void aTaskThatWillNotRunIsToldSo() {
        byte refusedRole = 2, throwingRole = 3;
        List<String> trace = new CopyOnWriteArrayList<>();
        TaskInterceptor gate = new TaskInterceptor() {
            @Override public boolean before(Context context) {
                if (context.businessType() == throwingRole) throw new IllegalStateException("boom");
                return context.businessType() != refusedRole;
            }
            @Override public void after(Context context, Throwable failure) { trace.add("after"); }
        };
        TaskInterceptor outer = new TaskInterceptor() {
            @Override public void after(Context context, Throwable failure) { trace.add("outer after"); }
        };
        GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.striped(1))
                .intercept(List.of(outer, gate)).errorHandler((context, cause) -> {}).build();
        runtime.execute(GameContext.of(PLAYER, 7), new Holding(trace, "accepted"));
        runtime.execute(GameContext.of(PLAYER, 7, refusedRole, 1), new Holding(trace, "stopped"));
        runtime.execute(GameContext.of(PLAYER, 7, throwingRole, 1), new Holding(trace, "broken"));
        runtime.close();
        GameRuntimeException refused = assertThrows(GameRuntimeException.class,
                () -> runtime.execute(GameContext.of(PLAYER, 7), new Holding(trace, "late")));
        assertEquals(RUNTIME_CLOSED, refused.errorCode());
        assertEquals(0, refused.getStackTrace().length, "refusals come in floods, and record no stack trace");
        assertEquals(List.of("accepted ran", "after", "outer after", "outer after", "stopped refused", "outer after", "broken refused",
                "late refused"), trace);
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void whatARefusedTaskThrowsGoesToTheErrorHandlerAndItsRouteCarriesOn(String name, Supplier<RouteExecutor> executor) throws Exception {
        byte refusedRole = 2;
        BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        CountDownLatch next = new CountDownLatch(1);
        TaskInterceptor gate = new TaskInterceptor() {
            @Override public boolean before(Context context) { return context.businessType() != refusedRole; }
        };
        GameRuntime runtime = GameRuntime.builder().domain(PLAYER, executor.get()).intercept(List.of(gate))
                .errorHandler((context, cause) -> errors.add(cause)).build();
        runtime.execute(GameContext.of(PLAYER, 7, refusedRole, 1), new GameTask<Context>() {
            @Override public void run(Context context) {}
            @Override public void refused(Context context) { throw new IllegalStateException("released twice"); }
        });
        assertEquals("released twice", errors.poll(5, TimeUnit.SECONDS).getMessage());
        runtime.execute(GameContext.of(PLAYER, 7), context -> next.countDown());
        assertTrue(next.await(5, TimeUnit.SECONDS), "the route still runs tasks");
        runtime.shutdown();
        assertTrue(runtime.awaitTermination(Duration.ofSeconds(5)), "and the runtime can finish");
    }

    @Test void closingFromATaskIsRefused() throws Exception {
        BlockingQueue<Object> errors = new LinkedBlockingQueue<>();
        AtomicReference<GameRuntime> self = new AtomicReference<>();
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads())
                .errorHandler((context, cause) -> errors.add(cause)).build()) {
            self.set(runtime);
            runtime.execute(GameContext.of(PLAYER, 1), context -> self.get().close());
            assertTrue(errors.poll(5, TimeUnit.SECONDS) instanceof IllegalStateException);
        }
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void aTaskCanQueryShutdownButCannotWaitForItself(String name, Supplier<RouteExecutor> executor) throws Exception {
        BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, executor.get())
                .errorHandler((context, cause) -> errors.add(cause)).build()) {
            runtime.execute(GameContext.of(PLAYER, 1), context -> {
                assertFalse(runtime.awaitTermination(Duration.ofSeconds(1)));
                runtime.shutdown();
                assertFalse(runtime.isTerminated());
                assertFalse(runtime.awaitTermination(Duration.ZERO));
                runtime.awaitTermination(Duration.ofMillis(50));
                throw new AssertionError("the task was allowed to wait for itself");
            });
            assertTrue(errors.poll(5, TimeUnit.SECONDS) instanceof IllegalStateException);
            assertTrue(runtime.awaitTermination(Duration.ofSeconds(5)));
        }
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void anErrorHandlerCanShutDownButCannotWaitForItself(String name, Supplier<RouteExecutor> executor) throws Exception {
        AtomicReference<GameRuntime> self = new AtomicReference<>();
        CountDownLatch handled = new CountDownLatch(1);
        GameRuntime runtime = GameRuntime.builder().domain(PLAYER, executor.get()).errorHandler((context, cause) -> {
            assertFalse(Context.hasCurrent());
            assertThrows(IllegalStateException.class, () -> self.get().close());
            self.get().shutdown();
            assertFalse(self.get().isTerminated());
            assertThrows(IllegalStateException.class, () -> self.get().awaitTermination(Duration.ofMillis(50)));
            handled.countDown();
        }).build();
        self.set(runtime);
        runtime.execute(GameContext.of(PLAYER, 1), context -> { throw new IllegalStateException("boom"); });
        assertTrue(handled.await(5, TimeUnit.SECONDS));
        assertTrue(runtime.awaitTermination(Duration.ofSeconds(5)));
        runtime.close();
    }

    @Test void failedCleanupDoesNotHideTheRefusal() {
        GameRuntime runtime = runtime(RouteExecutors::virtualThreads);
        runtime.close();
        IllegalStateException cleanup = new IllegalStateException("cleanup");
        GameTask<GameContext> task = new GameTask<>() {
            @Override public void run(GameContext context) { throw new AssertionError(); }
            @Override public void refused(GameContext context) { throw cleanup; }
        };
        GameRuntimeException refusal = assertThrows(GameRuntimeException.class,
                () -> runtime.execute(GameContext.of(PLAYER, 1), task));
        assertEquals(RUNTIME_CLOSED, refusal.errorCode());
        assertEquals(List.of(cleanup), List.of(refusal.getSuppressed()));
    }

    @ParameterizedTest(name = "{0}") @MethodSource("executors")
    void closeFinishesAcceptedWorkAndRestoresTheInterrupt(String name, Supplier<RouteExecutor> executor) {
        GameRuntime runtime = runtime(executor);
        CountDownLatch finished = new CountDownLatch(1);
        runtime.execute(GameContext.of(PLAYER, 1), context -> runtime.execute(GameContext.of(WORLD, 2), next -> finished.countDown()));
        Thread.currentThread().interrupt();
        try {
            runtime.close();
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertTrue(runtime.isTerminated());
        assertEquals(0, finished.getCount());
    }

    @Test void configurationIsValidated() {
        assertThrows(IllegalStateException.class, () -> GameRuntime.builder().build());
        RouteExecutor players = RouteExecutors.virtualThreads(), world = RouteExecutors.virtualThreads();
        GameRuntime.Builder builder = GameRuntime.builder().domain(PLAYER, players);
        assertThrows(IllegalArgumentException.class, () -> builder.businessIdDomains(List.of(WORLD)).build());
        assertThrows(IllegalArgumentException.class, () -> builder.domain(PLAYER, world));
        assertThrows(IllegalArgumentException.class, () -> builder.domain(WORLD, players));
        try (GameRuntime runtime = builder.domain(WORLD, world).build()) {
            assertFalse(runtime.routesByBusinessId(PLAYER));
            assertTrue(runtime.routesByBusinessId(WORLD));
            assertThrows(IllegalArgumentException.class, () -> runtime.execute(GameContext.of(99, 1), context -> {}));
        }
    }
}
