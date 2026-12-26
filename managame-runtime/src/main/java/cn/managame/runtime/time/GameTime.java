package cn.managame.runtime.time;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The game's wall clock and time zone, set in one place for the whole process: business code reads dates and times
 * here, and all game timers schedule on it. Clock changes signal each wheel to reschedule its pending timers.
 * Infrastructure timeouts and elapsed-time measurements use a monotonic clock.
 */
public final class GameTime {
    private static final CopyOnWriteArrayList<Runnable> wheels = new CopyOnWriteArrayList<>();
    private static Clock base = Clock.systemDefaultZone();
    private static Duration offset = Duration.ZERO;
    private static volatile Clock clock = base;
    private static volatile Clock fixedClock;

    private GameTime() {}

    public static long currentTimeMillis() {
        return clock.millis();
    }

    /** The current date and time in the game's zone. */
    public static LocalDateTime now() {
        return LocalDateTime.now(clock);
    }

    /** The game's time zone, in which dates and cron expressions are read; the system's unless set. */
    public static ZoneId zone() {
        return clock.getZone();
    }

    /** The clock itself, whose zone is the game's. */
    public static Clock clock() {
        return clock;
    }

    /** Whether the given snapshot will stand still until another clock change. For timer scheduling only. */
    public static boolean isFixed(Clock snapshot) { return snapshot != null && snapshot == fixedClock; }

    /** Registers a non-blocking wheel notification and returns its removal action. Internal to the runtime. */
    public static Runnable onChange(Runnable notifyWheel) {
        wheels.add(Objects.requireNonNull(notifyWheel, "notifyWheel"));
        return () -> wheels.remove(notifyWheel);
    }

    /** Replaces the clock, for tests or to shift the game's time; its zone becomes the game's. */
    public static synchronized void setClock(Clock newClock) {
        update(Objects.requireNonNull(newClock, "newClock"), Duration.ZERO);
    }

    /**
     * Shifts the current game time by {@code amount}, negative to move back, preserving the zone and whether
     * the clock runs or is fixed. Changes accumulate until setClock or resetClock. Timers adjust asynchronously.
     */
    public static synchronized void advance(Duration amount) {
        if (Objects.requireNonNull(amount, "amount").isZero()) return;
        update(base, offset.plus(amount));
    }

    /** Sets the game's time zone, once at startup as a rule, keeping the clock's time. */
    public static synchronized void setZone(ZoneId zone) {
        if (Objects.requireNonNull(zone, "zone").equals(clock.getZone())) return;
        update(base.withZone(zone), offset);
    }

    /** Restores the system clock, keeping the game's zone. */
    public static synchronized void resetClock() {
        setClock(Clock.system(clock.getZone()));
    }

    private static void update(Clock source, Duration shift) {
        // Only a known fixed clock can wait indefinitely for the next explicit change.
        Instant instant = source.instant();
        boolean fixed = Clock.fixed(instant, source.getZone()).equals(source);
        Clock shifted = fixed && !shift.isZero() ? Clock.fixed(instant.plus(shift), source.getZone()) : Clock.offset(source, shift);
        base = source;
        offset = shift;
        fixedClock = fixed ? shifted : null;
        clock = shifted;
        for (Runnable wheel : wheels) wheel.run();
    }
}
