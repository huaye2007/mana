package cn.managame.runtime.timer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.Metadata;
import cn.managame.MetadataKey;
import cn.managame.runtime.Context;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameRuntimeException;
import cn.managame.runtime.GameTask;
import cn.managame.runtime.RequestContext;
import cn.managame.runtime.TaskInterceptor;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.annotation.HandleMethod;
import cn.managame.runtime.dispatch.Dispatcher;
import cn.managame.runtime.dispatch.HandleContext;
import cn.managame.runtime.dispatch.HandleResult;
import cn.managame.runtime.executor.RouteExecutor;
import cn.managame.runtime.executor.RouteExecutors;
import cn.managame.runtime.time.GameTime;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.util.HashedWheelTimer;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GameTimerTest {
    private static final int PLAYER = 1, WORLD = 2;
    private static final byte PLAYER_ID = 1;
    private static final MetadataKey<String> TRACE = MetadataKey.stringKey(1);

    private record Request(int domain, long routeKey, byte businessType, long businessId, Metadata metadata)
            implements RequestContext {
        @Override public <T> void put(MetadataKey<T> key, T value) { throw new UnsupportedOperationException("nothing is put here"); }
        @Override public boolean reply(Object result) { return true; }
        @Override public boolean fail(int errorCode) { return true; }
    }

    private GameRuntime runtime;
    private GameTimer timer;

    @Test void aLateWheelSkipsWholePeriodsAfterOneAttempt() {
        Instant due = Instant.EPOCH;
        assertEquals(0, GameTimer.missedPeriods(due, due.minusNanos(1), 10));
        assertEquals(0, GameTimer.missedPeriods(due, due, 10));
        assertEquals(0, GameTimer.missedPeriods(due, due.plusNanos(9), 10));
        assertEquals(1, GameTimer.missedPeriods(due, due.plusNanos(10), 10));
        assertEquals(3, GameTimer.missedPeriods(due, due.plusNanos(39), 10));
        assertEquals(1_000_000_000, GameTimer.missedPeriods(due, due.plusSeconds(10), 10));
    }

    @Test void anUnknownDomainOrZeroKeyFailsBeforeAnyTimerIsScheduled() {
        for (GameContext invalid : List.of(GameContext.of(99, 1), GameContext.of(WORLD, 0))) {
            assertThrows(IllegalArgumentException.class, () -> timer.after(invalid, Duration.ZERO, context -> {}));
            assertThrows(IllegalArgumentException.class, () -> timer.every(invalid, Duration.ofSeconds(1), context -> {}));
            assertThrows(IllegalArgumentException.class, () -> timer.at(invalid, 0, context -> {}));
            assertThrows(IllegalArgumentException.class, () -> timer.cron(invalid, "* * * * * *", context -> {}));
        }
    }

    @BeforeEach void start() {
        runtime = GameRuntime.builder()
                .domain(PLAYER, RouteExecutors.virtualThreads())
                .domain(WORLD, RouteExecutors.striped(1)).build();
        timer = new GameTimer(runtime);
    }

    @AfterEach void stop() {
        timer.close();
        runtime.close();
    }

    @Test void runsOnceAfterTheDelayWithItsContext() throws Exception {
        BlockingQueue<Object> seen = new LinkedBlockingQueue<>();
        GameContext world = GameContext.of(WORLD, 1);
        long start = System.nanoTime();
        Scheduled scheduled = timer.after(world, Duration.ofMillis(100), context -> seen.add(Context.current()));
        assertSame(world, seen.poll(5, TimeUnit.SECONDS));
        assertTrue(System.nanoTime() - start >= TimeUnit.MILLISECONDS.toNanos(100));
        assertTrue(scheduled.isDone());
        assertFalse(scheduled.cancel(), "a one-shot timer cannot be cancelled after its task starts");
        assertNull(seen.poll(200, TimeUnit.MILLISECONDS), "a one-shot timer fires once");
    }

    @Test void withoutAContextItUsesAPlainCopyOfTheCallingTasksContext() throws Exception {
        BlockingQueue<Object> seen = new LinkedBlockingQueue<>();
        Request request = new Request(PLAYER, 1001, PLAYER_ID, 1001, Metadata.builder().put(TRACE, "t1").build());
        runtime.execute(request, context -> timer.after(Duration.ofMillis(10), later -> seen.add(Context.current())));
        Context fired = (Context) seen.poll(5, TimeUnit.SECONDS);
        assertEquals(GameContext.copyOf(request), fired);
        assertFalse(fired instanceof RequestContext, "a timer cannot answer the request that set it");
        assertThrows(IllegalStateException.class, () -> timer.after(Duration.ofMillis(10), context -> {}),
                "outside a task there is no context to take");
    }

    /** Each firing is a task of its own: what one puts in its context, as an interceptor giving it a trace id, is not the next one's. */
    @Test void eachFiringOfATimerThatRepeatsHasACopyOfItsContext() throws Exception {
        BlockingQueue<String> seen = new LinkedBlockingQueue<>();
        GameContext world = GameContext.of(WORLD, 1);
        Scheduled ticking = timer.every(world, Duration.ofMillis(20), context -> {
            seen.add("came with " + context.metadata().get(TRACE));
            context.put(TRACE, "put by a firing");
        });
        assertEquals("came with null", seen.poll(5, TimeUnit.SECONDS));
        assertEquals("came with null", seen.poll(5, TimeUnit.SECONDS), "what the first firing put is not in the second's context");
        assertTrue(ticking.cancel());
        assertTrue(world.metadata().isEmpty(), "nor in the context the timer was set with");
    }

    @Test void periodicTimersRepeatUntilCancelled() throws Exception {
        AtomicInteger fired = new AtomicInteger();
        CountDownLatch three = new CountDownLatch(3);
        Scheduled scheduled = timer.every(GameContext.of(WORLD, 1), Duration.ofMillis(20), context -> {
            fired.incrementAndGet();
            three.countDown();
        });
        assertTrue(three.await(5, TimeUnit.SECONDS));
        assertTrue(scheduled.cancel());
        assertFalse(scheduled.cancel());
        TimeUnit.MILLISECONDS.sleep(50); // a firing handed over just before cancel may still run
        int afterCancel = fired.get();
        TimeUnit.MILLISECONDS.sleep(100);
        assertEquals(afterCancel, fired.get());
        assertTrue(scheduled.isDone());
    }

    @Test void aCancelledTimerNeverFires() throws Exception {
        AtomicInteger fired = new AtomicInteger();
        Scheduled scheduled = timer.after(GameContext.of(WORLD, 1), Duration.ofMillis(100), context -> fired.incrementAndGet());
        assertTrue(scheduled.cancel());
        TimeUnit.MILLISECONDS.sleep(200);
        assertEquals(0, fired.get());
    }

    @Test void aTimerCancelledOnItsRouteRunsNoMore() throws Exception {
        GameContext route = GameContext.of(PLAYER, 7);
        AtomicInteger fired = new AtomicInteger();
        GameTask<GameContext> task = new GameTask<>() {
            @Override public void run(GameContext context) { fired.incrementAndGet(); }
            @Override public void refused(GameContext context) { fired.incrementAndGet(); }
        };
        List<Boolean> stopped = new CopyOnWriteArrayList<>();
        CountDownLatch behind = new CountDownLatch(1);
        runtime.execute(route, context -> {
            Scheduled tick = timer.every(route, Duration.ofMillis(20), task);
            Scheduled expiry = timer.after(route, Duration.ofMillis(20), task);
            TimeUnit.MILLISECONDS.sleep(100);   // both are due, and wait for this task behind it
            stopped.addAll(List.of(tick.cancel(), expiry.cancel(), expiry.isDone()));
            runtime.execute(route, later -> behind.countDown());
        });
        assertTrue(behind.await(5, TimeUnit.SECONDS));
        assertEquals(List.of(true, true, true), stopped);
        assertEquals(0, fired.get(), "what waited on the route found its timer cancelled");
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void aCancelledTimeoutCannotReachInterceptorsAndAnswerTheRequest(boolean virtual) throws Exception {
        RouteExecutor executor = virtual ? RouteExecutors.virtualThreads() : RouteExecutors.striped(1);
        AtomicInteger requests = new AtomicInteger();
        TaskInterceptor gate = new TaskInterceptor() {
            @Override public boolean before(Context context) {
                return !(context instanceof RequestContext) || requests.incrementAndGet() == 1;
            }
        };
        BlockingQueue<HandleResult> answers = new LinkedBlockingQueue<>();
        try (var game = GameRuntime.builder().domain(PLAYER, executor).intercept(List.of(gate)).build();
             var clock = new GameTimer(game, Duration.ofMillis(1))) {
            @Domain(value = PLAYER, routeKey = 7) class Lookup {
                @HandleMethod void lookup(HandleContext request, String message) throws InterruptedException {
                    Scheduled timeout = clock.after(request, Duration.ZERO, c -> c.fail(10_001));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                    while (executor.pending() < 2 && System.nanoTime() < deadline) Thread.sleep(1);
                    assertEquals(2, executor.pending(), "the timeout is waiting behind this task");
                    assertTrue(timeout.cancel());
                    game.execute(GameContext.copyOf(request), _ -> request.reply("done"));
                }
            }
            Dispatcher.builder(game).register(List.of(new Lookup())).build()
                    .dispatch(GameContext.of(PLAYER, 7), "lookup", answers::add);
            HandleResult answer = answers.poll(5, TimeUnit.SECONDS);
            assertNotNull(answer);
            assertEquals("done", answer.data(), answer::toString);
        }
        assertEquals(1, requests.get());
        assertTrue(answers.isEmpty());
    }

    @Test void aPeriodicTaskSlowerThanItsPeriodSkipsFiringsRatherThanFillItsRoute() throws Exception {
        RouteExecutor executor = RouteExecutors.virtualThreads();
        AtomicInteger ran = new AtomicInteger();
        long most = 0;
        try (GameRuntime slow = GameRuntime.builder().domain(PLAYER, executor).build(); GameTimer fast = new GameTimer(slow, Duration.ofMillis(1))) {
            fast.every(GameContext.of(PLAYER, 7), Duration.ofMillis(5), context -> {
                ran.incrementAndGet();
                TimeUnit.MILLISECONDS.sleep(25);
            });
            for (int i = 0; i < 40; i++) {
                most = Math.max(most, executor.pending());
                TimeUnit.MILLISECONDS.sleep(5);
            }
        }
        assertTrue(most <= 2, "the running one, and the next as it ends; saw " + most);
        assertTrue(ran.get() >= 2, "it goes on as each firing finishes");
    }

    @Test void aCronTaskStillRunningSkipsItsNextTimes() throws Exception {
        RouteExecutor executor = RouteExecutors.virtualThreads();
        CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
        long pending;
        try (GameRuntime slow = GameRuntime.builder().domain(PLAYER, executor).build(); GameTimer fast = new GameTimer(slow, Duration.ofMillis(1))) {
            fast.cron(GameContext.of(PLAYER, 7), "* * * * * *", context -> {
                started.countDown();
                release.await();
            });
            started.await(3, TimeUnit.SECONDS);
            TimeUnit.MILLISECONDS.sleep(2200);   // two more seconds come round
            pending = executor.pending();
            release.countDown();
        }
        assertEquals(1, pending, "the running one alone");
    }

    @Test void refusedOneShotsReleaseTheirBuffersWithAndWithoutAGroup() throws Exception {
        GameContext route = GameContext.of(PLAYER, 7);
        TaskInterceptor gate = new TaskInterceptor() {
            @Override public boolean before(Context context) { return context == route; }
        };
        BlockingQueue<Context> refused = new LinkedBlockingQueue<>();
        ByteBuf body = Unpooled.buffer().retain();
        GameTask<GameContext> task = new GameTask<>() {
            @Override public void run(GameContext context) { throw new AssertionError("refused"); }
            @Override public void refused(GameContext context) {
                body.release();
                refused.add(Context.current());
            }
        };
        GameContext first = GameContext.copyOf(route), second = GameContext.copyOf(route);
        try (GameRuntime gated = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads()).intercept(List.of(gate)).build();
             GameTimer fast = new GameTimer(gated, Duration.ofMillis(1))) {
            gated.execute(route, _ -> {
                fast.after(first, Duration.ZERO, task);
                fast.group().after(second, "buff", Duration.ZERO, task);
            });
            Context a = refused.poll(5, TimeUnit.SECONDS);
            Context b = refused.poll(5, TimeUnit.SECONDS);
            assertTrue(a == first && b == second || a == second && b == first);
            assertEquals(0, body.refCnt());
        } finally {
            if (body.refCnt() > 0) body.release(body.refCnt());
        }
        assertTrue(refused.isEmpty());
    }

    @Test void aPeriodicTimerGoesOnAfterAnInterceptorRefusesAFiring() throws Exception {
        AtomicInteger befores = new AtomicInteger();
        TaskInterceptor gate = new TaskInterceptor() {
            @Override public boolean before(Context context) { return befores.incrementAndGet() > 3; }
        };
        CountDownLatch fired = new CountDownLatch(1);
        AtomicInteger refusals = new AtomicInteger();
        try (GameRuntime gated = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads()).intercept(List.of(gate)).build();
             GameTimer fast = new GameTimer(gated, Duration.ofMillis(1))) {
            fast.every(GameContext.of(PLAYER, 7), Duration.ofMillis(5), new GameTask<GameContext>() {
                @Override public void run(GameContext context) { fired.countDown(); }
                @Override public void refused(GameContext context) { refusals.incrementAndGet(); }
            });
            assertTrue(fired.await(5, TimeUnit.SECONDS));
            assertEquals(3, refusals.get());
        }
    }

    @Test void aOneShotTimerDueOnAFullRouteStillRuns() throws Exception {
        GameContext route = GameContext.of(PLAYER, 7);
        AtomicInteger fired = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        Scheduled expiry;
        try (GameRuntime full = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads(1, Duration.ofSeconds(60))).build();
             GameTimer fast = new GameTimer(full, Duration.ofMillis(1))) {
            full.execute(route, context -> release.await());
            full.execute(route, context -> {});
            assertThrows(GameRuntimeException.class, () -> full.execute(route, context -> {}), "the route takes no more from outside");
            expiry = fast.after(route, Duration.ofMillis(5), context -> fired.incrementAndGet());
            TimeUnit.MILLISECONDS.sleep(100);   // due meanwhile, with the route still full
            release.countDown();
            for (int i = 0; i < 500 && fired.get() == 0; i++) TimeUnit.MILLISECONDS.sleep(10);
        }
        assertEquals(1, fired.get(), "what a timer was set for happens, however full its route");
        assertTrue(expiry.isDone());
    }

    @Test void aOneShotTimerDueAfterTheRuntimeShutDownNeverRuns() throws Exception {
        AtomicInteger fired = new AtomicInteger();
        CountDownLatch refused = new CountDownLatch(1);
        runtime.close();
        Scheduled expiry = timer.after(GameContext.of(WORLD, 1), Duration.ZERO, new GameTask<GameContext>() {
            @Override public void run(GameContext context) { fired.incrementAndGet(); }
            @Override public void refused(GameContext context) { refused.countDown(); }
        });
        assertTrue(refused.await(5, TimeUnit.SECONDS));
        assertTrue(expiry.isDone(), "the timer ended");
        assertEquals(0, fired.get());
    }

    @Test void theWheelCannotCloseItselfOrPreventAnExternalClose() throws Exception {
        GameContext world = GameContext.of(WORLD, 1);
        Scheduled pending = timer.after(world, Duration.ofHours(1), context -> {});
        BlockingQueue<Thread> refused = new LinkedBlockingQueue<>();
        runtime.shutdown();
        timer.after(world, Duration.ZERO, new GameTask<GameContext>() {
            @Override public void run(GameContext context) { throw new AssertionError(); }
            @Override public void refused(GameContext context) {
                assertThrows(IllegalStateException.class, timer::close);
                refused.add(Thread.currentThread());
            }
        });
        Thread worker = refused.poll(5, TimeUnit.SECONDS);
        assertNotNull(worker);
        assertFalse(pending.isDone(), "the failed close left the timer open");
        timer.close();
        assertTrue(pending.isDone());
        assertFalse(worker.isAlive());
    }

    @Test void wheelDoesNotInheritCallerLocals() throws Exception {
        runtime.shutdown();
        var local = new InheritableThreadLocal<String>();
        BlockingQueue<Boolean> inherited = new LinkedBlockingQueue<>();
        local.set("caller");
        try (GameTimer wheel = new GameTimer(runtime)) {
            wheel.after(GameContext.of(WORLD, 1), Duration.ZERO, new GameTask<GameContext>() {
                @Override public void run(GameContext context) { throw new AssertionError(); }
                @Override public void refused(GameContext context) { inherited.add(local.get() != null); }
            });
            assertEquals(Boolean.FALSE, inherited.poll(5, TimeUnit.SECONDS));
        } finally {
            local.remove();
        }
    }

    @Test void aTimerSetAfterCloseIsCancelledAndNeverFires() throws Exception {
        GameContext world = GameContext.of(WORLD, 1);
        AtomicInteger fired = new AtomicInteger();
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        CountDownLatch set = new CountDownLatch(1);
        try (GameRuntime closing = GameRuntime.builder().domain(WORLD, RouteExecutors.striped(1))
                .errorHandler((context, cause) -> errors.add(cause)).build()) {
            GameTimer closed = new GameTimer(closing, Duration.ofMillis(1));
            closed.close();
            List<Scheduled> late = new CopyOnWriteArrayList<>();
            // A task still finishing while the application shuts down, after its timers were closed.
            closing.execute(world, context -> {
                late.add(closed.after(Duration.ofMillis(5), later -> fired.incrementAndGet()));
                late.add(closed.at(GameTime.currentTimeMillis(), later -> fired.incrementAndGet()));
                late.add(closed.every(Duration.ofMillis(5), later -> fired.incrementAndGet()));
                late.add(closed.cron(world, "* * * * * *", later -> fired.incrementAndGet()));
                set.countDown();
            });
            assertTrue(set.await(5, TimeUnit.SECONDS), "the task was not failed by a closed timer: " + errors);
            for (Scheduled scheduled : late) {
                assertTrue(scheduled.isDone());
                assertFalse(scheduled.cancel());
            }
            TimeUnit.MILLISECONDS.sleep(100);
        }
        assertEquals(List.of(), errors);
        assertEquals(0, fired.get());
    }

    @Test void periodicTimersStopWhenTheRuntimeShutsDown() throws Exception {
        AtomicInteger fired = new AtomicInteger();
        CountDownLatch first = new CountDownLatch(1);
        Scheduled scheduled = timer.every(GameContext.of(WORLD, 1), Duration.ofMillis(10), context -> {
            fired.incrementAndGet();
            first.countDown();
        });
        assertTrue(first.await(5, TimeUnit.SECONDS));
        runtime.close();
        for (int i = 0; i < 100 && !scheduled.isDone(); i++) TimeUnit.MILLISECONDS.sleep(10);
        assertTrue(scheduled.isDone(), "the timer stopped itself");
    }

    @Test void aBrokenRefusalCallbackCannotKeepAPeriodicTimerAliveAfterShutdown() throws Exception {
        runtime.shutdown();
        AtomicInteger refused = new AtomicInteger();
        Scheduled scheduled = timer.every(GameContext.of(WORLD, 1), Duration.ofMillis(10), new GameTask<GameContext>() {
            @Override public void run(GameContext context) { throw new AssertionError(); }
            @Override public void refused(GameContext context) {
                refused.incrementAndGet();
                throw new IllegalStateException("cleanup");
            }
        });
        for (int i = 0; i < 100 && !scheduled.isDone(); i++) TimeUnit.MILLISECONDS.sleep(10);
        assertTrue(scheduled.isDone());
        assertEquals(1, refused.get());
    }

    @Test void aTimerPerPlayerScales() throws Exception {
        int players = 100_000;
        AtomicInteger fired = new AtomicInteger();
        CountDownLatch kept = new CountDownLatch(players / 2);
        Scheduled[] timers = new Scheduled[players];
        for (int id = 0; id < players; id++)
            // Half a second at least, so that adding and cancelling them all ends before any fires, even on a busy machine.
            timers[id] = timer.after(GameContext.of(PLAYER, id + 1), Duration.ofMillis(500 + id % 50), context -> {
                fired.incrementAndGet();
                kept.countDown();
            });
        for (int id = 1; id < players; id += 2) assertTrue(timers[id].cancel());
        assertTrue(kept.await(10, TimeUnit.SECONDS));
        TimeUnit.MILLISECONDS.sleep(200);
        assertEquals(players / 2, fired.get(), "cancelled timers never fire");
    }

    @Test void closingTheTimerCancelsWhatIsPending() throws Exception {
        AtomicInteger fired = new AtomicInteger();
        Scheduled scheduled = timer.after(GameContext.of(WORLD, 1), Duration.ofMillis(100), context -> fired.incrementAndGet());
        timer.close();
        TimeUnit.MILLISECONDS.sleep(200);
        assertEquals(0, fired.get());
        assertTrue(scheduled.isDone());
    }

    /** A retained handle must not keep other tasks alive through its Netty timeout. */
    private static void assertDetached(Scheduled scheduled) throws ReflectiveOperationException {
        var field = scheduled.getClass().getDeclaredField("timeout");
        field.setAccessible(true);
        assertTrue(scheduled.isDone());
        assertNull(field.get(scheduled));
    }

    @Test void cancellationAndOneShotCompletionDetachTheTimeout() throws Exception {
        GameContext world = GameContext.of(WORLD, 1);
        Scheduled periodic = timer.every(world, Duration.ofHours(1), context -> {});
        assertTrue(periodic.cancel());
        assertDetached(periodic);
        for (Duration delay : List.of(Duration.ZERO, Duration.ofMillis(1))) {
            CountDownLatch fired = new CountDownLatch(1);
            Scheduled once = timer.after(world, delay, context -> fired.countDown());
            assertTrue(fired.await(5, TimeUnit.SECONDS));
            assertDetached(once);
        }
    }

    @Test void closingDetachesZeroDelayTasksStillOnTheWheel() throws Exception {
        try (GameTimer slow = new GameTimer(runtime, Duration.ofSeconds(30))) {
            Scheduled pending = slow.after(GameContext.of(WORLD, 1), Duration.ZERO, context -> {});
            slow.close();
            assertDetached(pending);
        }
    }

    @Test void closingDrainsTheWheelBeforeItKeepsUnprocessedTimeouts() throws Exception {
        Scheduled pending = timer.after(GameContext.of(WORLD, 1), Duration.ofHours(1), context -> {});
        var field = GameTimer.class.getDeclaredField("wheel");
        field.setAccessible(true);
        HashedWheelTimer wheel = (HashedWheelTimer) field.get(timer);
        assertEquals(1, wheel.pendingTimeouts());
        timer.close();
        assertEquals(0, wheel.pendingTimeouts(), "the stopped wheel retains every unprocessed timeout");
        assertDetached(pending);
        assertFalse(pending.cancel());
    }

    @Test void closingWhileRegisteringLeavesNoActiveTimers() throws Exception {
        GameContext world = GameContext.of(WORLD, 1);
        Scheduled[] timers = new Scheduled[4096];
        CountDownLatch started = new CountDownLatch(1);
        Thread producer = Thread.startVirtualThread(() -> {
            for (int i = 0; i < timers.length; i++) {
                timers[i] = timer.after(world, Duration.ofHours(1), context -> {});
                if (i == timers.length / 2) started.countDown();
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        timer.close();
        producer.join();
        for (Scheduled scheduled : timers) assertTrue(scheduled.isDone());
        assertTrue(timer.after(world, Duration.ZERO, c -> {}).isDone());
    }

    class DailyJobs {
        final BlockingQueue<String> ran = new LinkedBlockingQueue<>();

        @Cron(domain = WORLD, routeKey = 7, value = "* * * * * *")
        void tick(GameContext context) { ran.add("tick on " + Context.current().routeKey() + " as " + context.routeKey()); }

        @Cron(domain = WORLD, routeKey = 1, value = "* * * * * *")
        String report() { return ran.add("report") ? "ignored" : null; }
    }

    @Test void cronTimersFireWhenTheirExpressionMatchesOnTheirRoute() throws Exception {
        BlockingQueue<Object> seen = new LinkedBlockingQueue<>();
        GameContext world = GameContext.of(WORLD, 1);
        Scheduled everySecond = timer.cron(world, "* * * * * *", context -> seen.add(Context.current()));
        Object first = seen.poll(3, TimeUnit.SECONDS), second = seen.poll(3, TimeUnit.SECONDS);
        assertEquals(world, first);
        assertEquals(world, second, "and again the next second");
        assertNotSame(first, second, "each firing with a copy of its own");
        assertTrue(everySecond.cancel());
        assertTrue(everySecond.isDone());
        assertThrows(IllegalArgumentException.class, () -> timer.cron(world, "0 0 5 * *", context -> {}));
        assertThrows(IllegalArgumentException.class, () -> timer.cron(GameContext.of(99, 1), "* * * * * *", context -> {}));
    }

    /** A running clock that now shows {@code time} in Shanghai, in {@code zone}. */
    private static Clock clockAt(String time, ZoneId zone) {
        Instant then = LocalDateTime.parse(time).atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        return Clock.offset(Clock.system(zone), Duration.between(Instant.now(), then));
    }

    @Test void cronTimersFollowGameTimesClockAndZone() throws Exception {
        Clock original = GameTime.clock();
        BlockingQueue<String> fired = new LinkedBlockingQueue<>();
        try {
            GameTime.setClock(clockAt("2026-11-01T04:59:58", ZoneOffset.UTC));   // 20:59:58 in the game's zone
            timer.cron(GameContext.of(WORLD, 1), "0 0 5 * * *", context -> fired.add("five"));
            GameTime.setZone(ZoneId.of("Asia/Shanghai"));
            assertEquals("five", fired.poll(4, TimeUnit.SECONDS), "rescheduled for five in Shanghai, two seconds away");
            GameTime.setClock(Clock.fixed(Instant.parse("2026-10-31T20:59:58Z"), ZoneId.of("Asia/Shanghai")));
            GameTime.advance(Duration.ofSeconds(3));
            assertNull(fired.poll(150, TimeUnit.MILLISECONDS), "the same five o'clock cannot fire twice");
            GameTime.advance(Duration.ofDays(1));
            assertEquals("five", fired.poll(4, TimeUnit.SECONDS), "the next day can fire");
        } finally {
            GameTime.setClock(original);
        }
    }

    @Test void registerSchedulesEveryCronMethod() throws Exception {
        DailyJobs jobs = new DailyJobs();
        List<Scheduled> scheduled = timer.register(List.of(jobs));
        assertEquals(2, scheduled.size());
        Set<String> ran = new HashSet<>();
        while (ran.size() < 2) ran.add(jobs.ran.poll(3, TimeUnit.SECONDS));
        assertEquals(Set.of("tick on 7 as 7", "report"), ran);
        for (Scheduled job : scheduled) assertTrue(job.cancel());
    }

    @Test void registerRefusesBadCronMethodsAndThenSchedulesNothing() throws Exception {
        AtomicInteger good = new AtomicInteger();
        class Broken {
            @Cron(domain = WORLD, routeKey = 1, value = "* * * * * *") void aGoodOne() { good.incrementAndGet(); }
            @Cron(domain = WORLD, routeKey = 1, value = "* * * * *") void zBadExpression() {}
        }
        class TakesAMessage { @Cron(domain = WORLD, routeKey = 1, value = "* * * * * *") void run(String message) {} }
        class UnknownDomain { @Cron(domain = 99, routeKey = 1, value = "* * * * * *") void run() {} }
        class ZeroKey { @Cron(domain = WORLD, routeKey = 0, value = "* * * * * *") void run() {} }
        for (Object bad : List.of(new Broken(), new TakesAMessage(), new UnknownDomain(), new ZeroKey()))
            assertThrows(IllegalArgumentException.class, () -> timer.register(List.of(bad)), bad.getClass().getSimpleName());
        TimeUnit.MILLISECONDS.sleep(1500);
        assertEquals(0, good.get(), "the good method of a refused object was not scheduled");
    }
}
