package cn.managame.runtime.timer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.runtime.Context;
import cn.managame.runtime.GameContext;
import cn.managame.runtime.GameRuntime;
import cn.managame.runtime.executor.RouteExecutors;
import cn.managame.runtime.time.GameTime;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GameTimeTimerTest {
    private static final int WORLD = 1;
    private static final Instant START = Instant.parse("2026-01-01T04:00:00Z");
    private final Clock original = GameTime.clock();
    private final GameContext world = GameContext.of(WORLD, 7);
    private final BlockingQueue<String> fired = new LinkedBlockingQueue<>();
    private final GameRuntime runtime = GameRuntime.builder().domain(WORLD, RouteExecutors.striped(1)).build();
    private final GameTimer timer = new GameTimer(runtime, Duration.ofMillis(1));

    @BeforeEach void freeze() { GameTime.setClock(Clock.fixed(START, ZoneOffset.UTC)); }

    @AfterEach void stop() {
        try {
            timer.close();
            runtime.close();
        } finally {
            GameTime.setClock(original);
        }
    }

    @Test void advancesAccumulateOnTheSameClockAndKeepItsZone() {
        for (int i = 0; i < 10_000; i++) GameTime.advance(Duration.ofMillis(1));
        assertEquals(START.plusSeconds(10), GameTime.clock().instant());
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        GameTime.setZone(zone);
        GameTime.advance(Duration.ofSeconds(-5));
        assertEquals(START.plusSeconds(5), GameTime.clock().instant());
        assertEquals(zone, GameTime.zone());
        assertEquals(12, GameTime.now().getHour());
        GameTime.resetClock();
        assertEquals(zone, GameTime.zone());
    }

    @Test void unchangedTimeAndZoneLeaveTheWheelsAlone() {
        GameTime.advance(Duration.ofSeconds(10));
        Clock snapshot = GameTime.clock();
        AtomicInteger changes = new AtomicInteger();
        Runnable unsubscribe = GameTime.onChange(changes::incrementAndGet);
        try {
            GameTime.advance(Duration.ZERO);
            GameTime.setZone(GameTime.zone());
            assertEquals(0, changes.get());
            assertSame(snapshot, GameTime.clock());
            GameTime.setZone(ZoneId.of("Asia/Shanghai"));
            GameTime.advance(Duration.ofSeconds(1));
            assertEquals(2, changes.get());
            assertEquals(START.plusSeconds(11), GameTime.clock().instant());
        } finally {
            unsubscribe.run();
        }
    }

    @Test void aFrozenClockAndARewindPostponeTheOriginalDeadline() throws Exception {
        Scheduled once = timer.after(world, Duration.ofMillis(10), context -> fired.add("after"));
        assertNull(fired.poll(60, TimeUnit.MILLISECONDS));
        GameTime.advance(Duration.ofHours(-1));
        GameTime.advance(Duration.ofHours(1).plusMillis(9));
        assertNull(fired.poll(60, TimeUnit.MILLISECONDS));
        GameTime.advance(Duration.ofMillis(1));
        assertEquals("after", fired.poll(5, TimeUnit.SECONDS));
        assertTrue(once.isDone());
        GameTime.advance(Duration.ofDays(1));
        assertNull(fired.poll(50, TimeUnit.MILLISECONDS));
    }

    @Test void atUsesEpochMillisAndTheSameContextRulesAsAfter() throws Exception {
        BlockingQueue<Context> contexts = new LinkedBlockingQueue<>();
        long now = GameTime.currentTimeMillis();
        assertThrows(IllegalStateException.class, () -> timer.at(now, c -> {}));
        timer.at(world, now - 1, contexts::add);
        assertSame(world, contexts.poll(5, TimeUnit.SECONDS));
        runtime.execute(world, context -> timer.at(now, contexts::add));
        Context copy = contexts.poll(5, TimeUnit.SECONDS);
        assertEquals(world, copy);
        assertNotSame(world, copy);
    }

    @Test void aJumpCrossingSeveralPeriodsFiresOnceAndKeepsTheOriginalPhase() throws Exception {
        timer.every(world, Duration.ofSeconds(10), context -> fired.add("tick"));
        GameTime.advance(Duration.ofSeconds(35));
        assertEquals("tick", fired.poll(5, TimeUnit.SECONDS));
        GameTime.advance(Duration.ofSeconds(-25));
        GameTime.advance(Duration.ofSeconds(29));
        assertNull(fired.poll(100, TimeUnit.MILLISECONDS), "10, 20 and 30 have already passed");
        GameTime.advance(Duration.ofSeconds(1));
        assertEquals("tick", fired.poll(5, TimeUnit.SECONDS), "the next deadline is 40");
        assertNull(fired.poll(50, TimeUnit.MILLISECONDS));
    }

    @Test void replacingTheClockAcrossSeveralDaysAttemptsBothKindsOfCronOnce() throws Exception {
        class Jobs {
            @Cron(value = "0 0 5 * * *", domain = WORLD, routeKey = 7) void reset() { fired.add("annotation"); }
        }
        timer.register(List.of(new Jobs()));
        timer.cron(world, "0 0 5 * * *", context -> fired.add("cron"));
        GameTime.setClock(Clock.fixed(START.plus(Duration.ofHours(50)), ZoneOffset.UTC));
        assertEquals(Set.of("cron", "annotation"), Set.of(fired.poll(5, TimeUnit.SECONDS), fired.poll(5, TimeUnit.SECONDS)));
        assertNull(fired.poll(60, TimeUnit.MILLISECONDS));
        GameTime.advance(Duration.ofHours(23));
        assertEquals(Set.of("cron", "annotation"), Set.of(fired.poll(5, TimeUnit.SECONDS), fired.poll(5, TimeUnit.SECONDS)));
    }

    @Test void closingAFrozenWheelCancelsUnarmedDeadlinesAndRefusesNewOnes() {
        Scheduled once = timer.at(world, START.plusSeconds(1).toEpochMilli(), context -> fired.add("once"));
        Scheduled tick = timer.every(world, Duration.ofSeconds(1), context -> fired.add("tick"));
        timer.close();
        assertTrue(once.isDone());
        assertTrue(tick.isDone());
        assertTrue(timer.after(world, Duration.ofMinutes(1), context -> {}).isDone());
        assertTrue(timer.cron(world, "0 0 5 * * *", context -> {}).isDone());
    }

    @Test void aFrozenDeadlineCanGoBackOntoARunningClock() throws Exception {
        timer.after(world, Duration.ofMillis(100), context -> fired.add("after"));
        GameTime.setClock(Clock.offset(Clock.systemUTC(), Duration.between(Instant.now(), START)));
        assertEquals("after", fired.poll(5, TimeUnit.SECONDS));
    }

    @Test void resetSignalsEveryOpenWheelAndCancellationSurvivesRescheduling() throws Exception {
        GameTime.setClock(Clock.fixed(Instant.EPOCH, ZoneOffset.UTC));
        try (GameTimer other = new GameTimer(runtime)) {
            Scheduled cancelled = other.at(world, 60_000, context -> fired.add("cancelled"));
            timer.after(world, Duration.ofHours(1), context -> fired.add("after"));
            other.at(world, 120_000, context -> fired.add("at"));
            GameTime.advance(Duration.ofSeconds(30));
            assertTrue(cancelled.cancel());
            GameTime.resetClock();
            assertEquals(Set.of("after", "at"), Set.of(fired.poll(5, TimeUnit.SECONDS), fired.poll(5, TimeUnit.SECONDS)));
            assertNull(fired.poll(60, TimeUnit.MILLISECONDS));
            assertFalse(cancelled.cancel());
        }
    }

    @Test void aClockChangeRacingRegistrationNeitherLosesNorDuplicatesDeadlines() throws Exception {
        int count = 4096;
        CountDownLatch done = new CountDownLatch(count), started = new CountDownLatch(1);
        Set<Integer> seen = ConcurrentHashMap.newKeySet();
        AtomicInteger calls = new AtomicInteger();
        long deadline = GameTime.currentTimeMillis() + 60_000;
        Thread producer = Thread.startVirtualThread(() -> {
            for (int i = 0; i < count; i++) {
                int id = i;
                timer.at(world, deadline, context -> {
                    calls.incrementAndGet();
                    if (seen.add(id)) done.countDown();
                });
                if (i == count / 2) started.countDown();
            }
        });
        assertTrue(started.await(5, TimeUnit.SECONDS));
        GameTime.advance(Duration.ofMinutes(1));
        producer.join();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        timer.close();
        runtime.close();
        assertEquals(count, calls.get());
    }
}
