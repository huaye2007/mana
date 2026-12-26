package cn.managame.runtime.timer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.Metadata;
import cn.managame.MetadataKey;
import cn.managame.metrics.Counter;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import cn.managame.runtime.Context;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.GameTask;
import cn.managame.runtime.RequestContext;
import cn.managame.runtime.executor.RouteExecutors;
import cn.managame.runtime.time.GameTime;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TimerGroupTest {
    private static final int PLAYER = 1, WORLD = 2;
    private static final byte PLAYER_ID = 1;

    /** A buff's expiry, as a game would key it. */
    private record BuffExpiry(int buffId) {}

    private static final MetadataKey<String> TRACE = MetadataKey.stringKey(1);

    private record Request(int domain, long routeKey, byte businessType, long businessId, Metadata metadata) implements RequestContext {
        @Override public <T> void put(MetadataKey<T> key, T value) { throw new UnsupportedOperationException("nothing is put here"); }
        @Override public boolean reply(Object result) { return true; }
        @Override public boolean fail(int errorCode) { return true; }
    }

    private final GameContext player = GameContext.of(PLAYER, 1001, PLAYER_ID, 1001);
    private final List<Throwable> errors = new CopyOnWriteArrayList<>();
    private final Map<String, LongAdder> calls = new ConcurrentHashMap<>();
    private GameRuntime runtime;
    private GameTimer timer;
    /** What a player's in-memory object keeps: its timers, by what they are for. */
    private TimerGroup timers;

    /** Counts the tasks run by domain. */
    private final class Backend implements Metrics {
        @Override public Counter counter(String name, String... tags) {
            if (!name.equals("managame.runtime.tasks.executed")) return amount -> {};
            return calls.computeIfAbsent(tags[1], domain -> new LongAdder())::add;
        }

        @Override public Meter counter(String name, LongSupplier count, String... tags) { return () -> {}; }

        @Override public Meter gauge(String name, DoubleSupplier value, String... tags) { return () -> {}; }
    }

    @BeforeEach void start() {
        runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads()).domain(WORLD, RouteExecutors.striped(1))
                .errorHandler((context, cause) -> errors.add(cause)).metrics(new Backend()).build();
        timer = new GameTimer(runtime, Duration.ofMillis(1));
        timers = timer.group();
    }

    @AfterEach void stop() {
        timer.close();
        runtime.close();
        assertEquals(List.of(), errors);
    }

    /** Runs {@code task} on the player's route and waits for it. */
    private void onRoute(GameTask<GameContext> task) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        runtime.execute(player, context -> {
            try {
                task.run(context);
            } finally {
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    @Test void aGroupedDeadlineCanReplaceADelayAndBeReplacedByAnotherDeadline() throws Exception {
        Clock original = GameTime.clock();
        try {
            long due = GameTime.currentTimeMillis() + Duration.ofHours(1).toMillis();
            BlockingQueue<String> fired = new LinkedBlockingQueue<>();
            onRoute(context -> {
                Scheduled old = timers.after("buff", Duration.ofMinutes(30), c -> fired.add("old"));
                Scheduled next = timers.at("buff", due, c -> fired.add("replaced"));
                timers.at(context, "buff", due, c -> {
                    assertSame(context, c);
                    assertEquals(0, timers.size());
                    fired.add("current");
                });
                assertTrue(old.isDone());
                assertFalse(next.cancel());
                assertEquals(1, timers.size());
            });
            GameTime.advance(Duration.ofHours(2));
            assertEquals("current", fired.poll(5, TimeUnit.SECONDS));
            assertEquals(0, timers.size());
        } finally {
            GameTime.setClock(original);
        }
    }

    @Test void aTimerRunsWithAPlainCopyOfTheContextOfTheTaskThatSetIt() throws Exception {
        BlockingQueue<Context> seen = new LinkedBlockingQueue<>();
        CountDownLatch set = new CountDownLatch(2);
        // Two requests of the player, each with its own metadata: the group keeps neither.
        List<Request> requests = List.of(new Request(PLAYER, 1001, PLAYER_ID, 1001, Metadata.builder().put(TRACE, "t1").build()),
                new Request(PLAYER, 1001, PLAYER_ID, 1001, Metadata.builder().put(TRACE, "t2").build()));
        for (Request request : requests) {
            runtime.execute(request, context -> {
                boolean first = request == requests.getFirst();
                timers.after(first ? "first" : "second", Duration.ofMillis(first ? 10 : 40), later -> seen.add(Context.current()));
                set.countDown();
            });
        }
        assertTrue(set.await(5, TimeUnit.SECONDS));
        for (Request request : requests) {
            Context fired = seen.poll(5, TimeUnit.SECONDS);
            assertEquals(GameContext.copyOf(request), fired, "the context of the task that set it, its metadata too");
            assertFalse(fired instanceof RequestContext, "a timer cannot answer the request that set it");
        }
    }

    @Test void aTimerSetWithAContextRunsWithIt() throws Exception {
        BlockingQueue<Object> seen = new LinkedBlockingQueue<>();
        GameContext given = new GameContext(PLAYER, 1001, PLAYER_ID, 1001, Metadata.builder().put(TRACE, "given").build());
        onRoute(context -> {
            timers.after(given, "once", Duration.ofMillis(10), later -> seen.add(later));
            timers.every(given, "tick", Duration.ofMillis(30), later -> seen.add(Context.current()));
        });
        assertSame(given, seen.poll(5, TimeUnit.SECONDS));
        assertEquals(given, seen.poll(5, TimeUnit.SECONDS), "a timer that repeats runs each firing with a copy of it");
        onRoute(context -> timers.cancelAll());
    }

    @Test void aKeySetAgainReplacesItsTimer() throws Exception {
        BlockingQueue<String> fired = new LinkedBlockingQueue<>();
        onRoute(context -> {
            timers.after(new BuffExpiry(7), Duration.ofMillis(20), later -> fired.add("first"));
            timers.every("tick", Duration.ofMillis(5), later -> fired.add("first tick"));
            timers.after(new BuffExpiry(7), Duration.ofMillis(40), later -> fired.add("renewed"));
            timers.after("tick", Duration.ofMillis(70), later -> fired.add("last tick"));
            timers.after(new BuffExpiry(8), Duration.ofMillis(100), later -> fired.add("another buff"));
        });
        assertEquals("renewed", fired.poll(5, TimeUnit.SECONDS));
        assertEquals("last tick", fired.poll(5, TimeUnit.SECONDS));
        assertEquals("another buff", fired.poll(5, TimeUnit.SECONDS), "other keys are left alone");
    }

    @Test void cancelStopsOneKeyAndCancelAllEveryTimer() throws Exception {
        AtomicInteger fired = new AtomicInteger();
        List<Boolean> cancelled = new CopyOnWriteArrayList<>();
        List<Scheduled> all = new CopyOnWriteArrayList<>();
        onRoute(context -> {
            all.add(timers.after(new BuffExpiry(7), Duration.ofMillis(20), later -> fired.incrementAndGet()));
            all.add(timers.every("tick", Duration.ofMillis(5), later -> fired.incrementAndGet()));
            all.add(timers.cron("reset", "* * * * * *", later -> fired.incrementAndGet()));
            cancelled.add(timers.cancel(new BuffExpiry(7)));
            cancelled.add(timers.cancel(new BuffExpiry(7)));
            cancelled.add(timers.cancel("never set"));
            timers.cancelAll();   // the player logs out
            cancelled.add(timers.cancel("tick"));
        });
        assertEquals(List.of(true, false, false, false), cancelled);
        for (Scheduled scheduled : all) assertTrue(scheduled.isDone());
        TimeUnit.MILLISECONDS.sleep(1200);
        assertEquals(0, fired.get());
    }

    @Test void cancellingHandlesFromAnotherThreadReleasesTheirKeys() throws Exception {
        List<Scheduled> handles = new CopyOnWriteArrayList<>();
        onRoute(context -> {
            handles.add(timers.after("once", Duration.ofMinutes(5), later -> {}));
            handles.add(timers.every("tick", Duration.ofMinutes(5), later -> {}));
            handles.add(timers.cron("reset", "0 0 5 * * *", later -> {}));
        });
        assertEquals(3, timers.size());
        for (Scheduled handle : handles) {
            assertTrue(handle.cancel());
            assertFalse(handle.cancel());
            assertTrue(handle.isDone());
        }
        assertEquals(0, timers.size());
    }

    @Test void cancellingAnOldHandleCannotRemoveItsReplacement() throws Exception {
        BlockingQueue<Scheduled> first = new LinkedBlockingQueue<>();
        onRoute(context -> first.add(timers.after("buff", Duration.ofMinutes(1), later -> {})));
        Scheduled old = first.remove();
        onRoute(context -> timers.every("buff", Duration.ofMinutes(1), later -> {}));
        assertFalse(old.cancel());
        assertEquals(1, timers.size());
        onRoute(context -> assertTrue(timers.cancel("buff")));
        assertEquals(0, timers.size());
    }

    @Test void concurrentHandleCancellationLeavesNewRegistrationsAlone() throws Exception {
        int count = 1000;
        List<Scheduled> first = new ArrayList<>();
        onRoute(context -> {
            for (int i = 0; i < count; i++) first.add(timers.after(i, Duration.ofMinutes(1), later -> {}));
        });
        Thread canceller = Thread.ofPlatform().start(() -> first.forEach(Scheduled::cancel));
        onRoute(context -> {
            for (int i = 0; i < count; i++) timers.every(i, Duration.ofMinutes(1), later -> {});
        });
        canceller.join();
        assertEquals(count, timers.size());
        onRoute(context -> timers.cancelAll());
        assertEquals(0, timers.size());
    }

    @Test void aTimerDueOnceLeavesTheGroupAsItRunsSoItsTaskCanSetItsKeyAgain() throws Exception {
        AtomicInteger fired = new AtomicInteger();
        CountDownLatch three = new CountDownLatch(3);
        List<Boolean> cancelled = new CopyOnWriteArrayList<>();
        GameTask<GameContext> again = new GameTask<>() {
            @Override public void run(GameContext context) {
                cancelled.add(timers.cancel("regen"));   // it has left the group: nothing to cancel
                if (fired.incrementAndGet() < 3) timers.after("regen", Duration.ofMillis(5), this);
                three.countDown();
            }
        };
        onRoute(context -> timers.after("regen", Duration.ofMillis(5), again));
        assertTrue(three.await(5, TimeUnit.SECONDS));
        TimeUnit.MILLISECONDS.sleep(50);
        assertEquals(3, fired.get());
        assertEquals(List.of(false, false, false), cancelled);
    }

    @Test void aMissingKeyIsRejectedBeforeScheduling() throws Exception {
        onRoute(context -> {
            GameTask<GameContext> task = later -> { throw new AssertionError("scheduled without a key"); };
            assertThrows(NullPointerException.class, () -> timers.after(null, Duration.ZERO, task));
            assertThrows(NullPointerException.class, () -> timers.at(null, 0, task));
            assertThrows(NullPointerException.class, () -> timers.every(null, Duration.ZERO, task));
            assertThrows(NullPointerException.class, () -> timers.cron(null, "invalid", task));
            assertEquals(0, timers.size());
        });
    }

    @Test void aGroupIsUsedFromTasksAndItsTimersRunOnTheirRoute() throws Exception {
        assertThrows(IllegalStateException.class, () -> timers.after("k", Duration.ofMillis(5), later -> {}), "outside a task");
        assertThrows(IllegalStateException.class, () -> timers.after(player, "k", Duration.ofMillis(5), later -> {}));
        assertThrows(IllegalStateException.class, () -> timers.cancel("k"));
        assertThrows(IllegalStateException.class, timers::cancelAll);
        BlockingQueue<Throwable> thrown = new LinkedBlockingQueue<>();
        AtomicInteger fired = new AtomicInteger();
        onRoute(context -> {
            for (GameContext elsewhere : List.of(GameContext.of(PLAYER, 2002), GameContext.of(WORLD, 1001))) {
                try {
                    timers.after(elsewhere, "k", Duration.ofMillis(5), later -> fired.incrementAndGet());
                    thrown.add(new AssertionError("a timer of the group was set for another route"));
                } catch (IllegalArgumentException expected) {
                    thrown.add(expected);
                }
            }
        });
        assertEquals(IllegalArgumentException.class, thrown.poll(5, TimeUnit.SECONDS).getClass());
        assertEquals(IllegalArgumentException.class, thrown.poll(5, TimeUnit.SECONDS).getClass());
        TimeUnit.MILLISECONDS.sleep(50);
        assertEquals(0, fired.get());
    }

    @Test void aGroupsTimerCountsOnceInThePlayersDomain() throws Exception {
        CountDownLatch fired = new CountDownLatch(1);
        onRoute(context -> timers.after("k", Duration.ofMillis(5), new Expire(fired)));
        assertTrue(fired.await(5, TimeUnit.SECONDS));
        runtime.close();
        assertEquals(2, calls.get("1").sum(), "one task sets the timer and one runs it");
        assertFalse(calls.containsKey("2"), "striped domains read their executor's count");
    }

    private record Expire(CountDownLatch fired) implements GameTask<GameContext> {
        @Override public void run(GameContext context) { fired.countDown(); }
    }
}
