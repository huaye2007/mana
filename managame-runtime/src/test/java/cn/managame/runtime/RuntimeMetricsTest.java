package cn.managame.runtime;

import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_OVERLOADED;
import static cn.managame.FrameworkErrorCodes.RUNTIME_CLOSED;
import static cn.managame.FrameworkErrorCodes.RUNTIME_EXECUTION_ERROR;
import static cn.managame.FrameworkErrorCodes.SUCCESS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.metrics.Counter;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import cn.managame.network.http.HttpExchange;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.annotation.EventMethod;
import cn.managame.runtime.annotation.HandleMethod;
import cn.managame.runtime.dispatch.Dispatcher;
import cn.managame.runtime.dispatch.HandleContext;
import cn.managame.runtime.dispatch.HandleResult;
import cn.managame.runtime.event.EventBus;
import cn.managame.runtime.executor.RouteExecutors;
import cn.managame.runtime.http.HttpMethod;
import cn.managame.runtime.http.HttpResult;
import cn.managame.runtime.http.HttpRoutes;
import cn.managame.runtime.timer.Cron;
import cn.managame.runtime.timer.GameTimer;
import io.netty.handler.codec.http.DefaultFullHttpRequest;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpVersion;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.Test;

class RuntimeMetricsTest {
    private static final int PLAYER = 1, WORLD = 2;
    private static final int GOLD_SHORT = 10_001;

    /** Stands in for a backend: adds up counters, and holds gauges until they are closed. */
    private static class Backend implements Metrics {
        private final Map<String, LongAdder> counts = new ConcurrentHashMap<>();
        private final Map<String, DoubleSupplier> gauges = new ConcurrentHashMap<>();

        private static String key(String name, String... tags) { return name + List.of(tags); }

        @Override public Counter counter(String name, String... tags) {
            return counts.computeIfAbsent(key(name, tags), key -> new LongAdder())::add;
        }

        @Override public Meter counter(String name, LongSupplier count, String... tags) { return gauge(name, count::getAsLong, tags); }

        @Override public Meter gauge(String name, DoubleSupplier value, String... tags) {
            gauges.put(key(name, tags), value);
            return () -> gauges.remove(key(name, tags));
        }

        long count(String name, String... tags) { return counts.get(key(name, tags)).sum(); }

        double gauge(String name, String... tags) { return gauges.get(key(name, tags)).getAsDouble(); }
    }

    private final Backend backend = new Backend();

    @Test void failedRegistrationRollsBackMetersIncludingTheUnfinishedDomain() {
        var registration = new IllegalStateException("registration failed");
        var cleanup = new IllegalStateException("cleanup failed");
        Backend broken = new Backend() {
            int registrations;

            @Override public Meter gauge(String name, DoubleSupplier value, String... tags) {
                int index = ++registrations;
                if (index == 6) throw registration; // the last gauge of the second domain
                Meter meter = super.gauge(name, value, tags);
                return () -> {
                    meter.close();
                    if (index == 1) throw cleanup;
                };
            }
        };
        var players = RouteExecutors.striped(1);
        var world = RouteExecutors.striped(1);
        try {
            var builder = GameRuntime.builder().domain(PLAYER, players).domain(WORLD, world).metrics(broken);
            assertSame(registration, assertThrows(IllegalStateException.class, builder::build));
            assertEquals(List.of(cleanup), List.of(registration.getSuppressed()));
            assertTrue(broken.gauges.isEmpty());
        } finally {
            players.shutdown();
            world.shutdown();
        }
    }

    @Test void aBrokenMeterCannotPreventTheRestFromClosingAcrossDomains() {
        var first = new IllegalStateException("first");
        var second = new IllegalStateException("second");
        Backend broken = new Backend() {
            int attempts;

            @Override public Meter gauge(String name, DoubleSupplier value, String... tags) {
                Meter meter = super.gauge(name, value, tags);
                return () -> {
                    meter.close();
                    if (++attempts == 1) throw first;
                    if (attempts == 2) throw second;
                };
            }
        };
        GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.striped(1))
                .domain(WORLD, RouteExecutors.striped(1)).metrics(broken).build();
        assertEquals(6, broken.gauges.size());
        assertSame(first, assertThrows(IllegalStateException.class, runtime::close));
        assertTrue(broken.gauges.isEmpty());
        assertEquals(List.of(second), List.of(first.getSuppressed()));
        assertTrue(runtime.isTerminated());
    }

    @Test void stripedDomainsExposeCompletionsWithoutUpdatingAnExecutionCounter() throws Exception {
        String executions = "managame.runtime.tasks.executed";
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.striped(2)).domain(WORLD, RouteExecutors.striped(1))
                .errorHandler((context, cause) -> {}).metrics(backend).build()) {
            assertEquals(0, backend.gauge(executions, "domain", "1"));
            runtime.execute(GameContext.of(PLAYER, 1), context -> {});
            runtime.handOn(GameContext.of(PLAYER, 2), context -> { throw new IllegalStateException("boom"); });
            runtime.execute(GameContext.of(WORLD, 1), context -> {});
            runtime.shutdown();
            assertTrue(runtime.awaitTermination(Duration.ofSeconds(5)));
            assertThrows(GameRuntimeException.class, () -> runtime.execute(PLAYER_ONE, context -> {}));
            assertEquals(2, backend.gauge(executions, "domain", "1"));
            assertEquals(1, backend.gauge(executions, "domain", "2"));
            assertFalse(backend.counts.containsKey(Backend.key(executions, "domain", "1")));
        }
        assertTrue(backend.gauges.isEmpty());
        assertEquals(1, backend.count("managame.runtime.tasks.failed", "domain", "1"));
        assertEquals(0, backend.count("managame.runtime.tasks.failed", "domain", "2"));
    }

    @Test void refusalsCountOnceInTheirDomainAndNeverAsExecuted() throws Exception {
        CountDownLatch running = new CountDownLatch(1), release = new CountDownLatch(1);
        GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads(1, Duration.ofSeconds(60))).metrics(backend).build();
        runtime.execute(GameContext.of(PLAYER, 1), context -> {
            running.countDown();
            release.await();
        });
        assertTrue(running.await(5, TimeUnit.SECONDS));
        runtime.execute(GameContext.of(PLAYER, 1), context -> {});
        GameRuntimeException full = assertThrows(GameRuntimeException.class, () -> runtime.execute(GameContext.of(PLAYER, 1), context -> {}));
        assertEquals(ROUTE_EXECUTOR_OVERLOADED, full.errorCode());
        release.countDown();
        runtime.close();
        assertThrows(GameRuntimeException.class, () -> runtime.execute(GameContext.of(PLAYER, 1), context -> {}));
        assertEquals(2, backend.count("managame.runtime.tasks.refused", "domain", "1"));
        assertEquals(2, executed(PLAYER));
    }

    @Test void aLateWheelCountsManyMissedPeriodsInOneUpdateAndKeepsFiring() throws Exception {
        BlockingQueue<Long> skipped = new LinkedBlockingQueue<>();
        Backend recording = new Backend() {
            @Override public Counter counter(String name, String... tags) {
                return name.equals("managame.runtime.timer.skipped") ? skipped::add : super.counter(name, tags);
            }
        };
        CountDownLatch ran = new CountDownLatch(2);
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads()).metrics(recording).build();
             GameTimer timer = new GameTimer(runtime, Duration.ofMillis(30))) {
            timer.every(PLAYER_ONE, Duration.ofMillis(1), context -> ran.countDown());
            Long first = skipped.poll(5, TimeUnit.SECONDS);
            assertTrue(first != null && first > 1, "missed periods in the first update: " + first);
            assertTrue(ran.await(5, TimeUnit.SECONDS));
        }
    }

    @Test void timersCountEveryOverlapButWarnOnlyOnceInABurst() throws Exception {
        Logger log = Logger.getLogger("cn.managame.runtime.timer");
        List<String> warnings = new CopyOnWriteArrayList<>();
        Handler capture = new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getLevel() == java.util.logging.Level.WARNING) warnings.add(record.getMessage());
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        CountDownLatch release = new CountDownLatch(1);
        log.addHandler(capture);
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.striped(1)).metrics(backend).build();
             GameTimer timer = new GameTimer(runtime)) {
            try {
                for (int key = 1; key <= 20; key++)
                    timer.every(GameContext.of(PLAYER, key), Duration.ofMillis(20), context -> release.await());
                await(() -> backend.count("managame.runtime.timer.skipped", "domain", "1") >= 20);
                assertEquals(1, warnings.size());
            } finally {
                release.countDown();
            }
        } finally {
            log.removeHandler(capture);
        }
    }

    @Test void gaugesReadWhatTheExecutorsHoldUntilClosed() throws Exception {
        CountDownLatch running = new CountDownLatch(2), release = new CountDownLatch(1);
        GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads()).domain(WORLD, RouteExecutors.striped(1))
                .metrics(backend).build();
        for (int domain : List.of(PLAYER, WORLD))
            runtime.execute(GameContext.of(domain, 1), context -> {
                running.countDown();
                release.await();
            });
        runtime.execute(GameContext.of(PLAYER, 1), context -> {});
        runtime.execute(GameContext.of(PLAYER, 2), context -> release.await());
        runtime.execute(GameContext.of(WORLD, 2), context -> {});
        assertTrue(running.await(5, TimeUnit.SECONDS));

        assertEquals(3, backend.gauge("managame.runtime.tasks.pending", "domain", "1"), "running or waiting, on two keys");
        assertEquals(2, backend.gauge("managame.runtime.routes.max_pending", "domain", "1"), "the fuller key");
        assertEquals(2, backend.gauge("managame.runtime.tasks.pending", "domain", "2"));
        assertEquals(2, backend.gauge("managame.runtime.routes.max_pending", "domain", "2"), "its one thread");

        release.countDown();
        runtime.close();
        assertFalse(backend.gauges.containsKey(Backend.key("managame.runtime.tasks.pending", "domain", "1")), "closing lets go of the executors");
    }

    record Buy(int item) {}
    record Broke(int item) {}
    record Boom(int item) {}
    record Later(int item) {}

    @Domain(PLAYER)
    static class Shop {
        final AtomicReference<HandleContext> held = new AtomicReference<>();
        final CountDownLatch holding = new CountDownLatch(1);

        @HandleMethod HandleResult buy(Buy buy) { return HandleResult.ok(buy.item()); }
        @HandleMethod HandleResult broke(Broke broke) { return HandleResult.fail(GOLD_SHORT); }
        @HandleMethod HandleResult boom(Boom boom) { throw new IllegalStateException("boom"); }
        @HandleMethod void later(HandleContext request, Later later) {
            held.set(request);
            holding.countDown();
        }
    }

    private static final GameContext PLAYER_ONE = GameContext.of(PLAYER, 1, (byte) 1, 1);

    private GameRuntime observed() {
        return GameRuntime.builder().businessIdDomains(List.of(PLAYER)).domain(PLAYER, RouteExecutors.virtualThreads()).errorHandler((context, cause) -> {}).metrics(backend).build();
    }

    private long executed(int domain) { return backend.count("managame.runtime.tasks.executed", "domain", String.valueOf(domain)); }

    @Test void brokenCountersDoNotLoseAnswersErrorsOrTheNextTask() throws Exception {
        Metrics broken = new Backend() {
            @Override public Counter counter(String name, String... tags) {
                return amount -> { throw new IllegalStateException(name); };
            }
        };
        List<Throwable> errors = new CopyOnWriteArrayList<>();
        GameRuntime runtime = GameRuntime.builder().businessIdDomains(List.of(PLAYER)).domain(PLAYER, RouteExecutors.virtualThreads())
                .metrics(broken).errorHandler((context, cause) -> errors.add(cause)).build();
        Dispatcher dispatcher = Dispatcher.builder(runtime).register(List.of(new Shop())).build();
        List<Integer> codes = new CopyOnWriteArrayList<>();
        Consumer<HandleResult> answer = result -> codes.add(result.code());
        dispatcher.dispatch(PLAYER_ONE, new Broke(1), answer);
        dispatcher.dispatch(PLAYER_ONE, new Boom(1), answer);
        dispatcher.dispatch(PLAYER_ONE, new Buy(1), answer);
        runtime.shutdown();
        assertTrue(runtime.awaitTermination(Duration.ofSeconds(5)));
        runtime.close();
        dispatcher.dispatch(PLAYER_ONE, new Buy(1), answer);
        assertEquals(List.of(GOLD_SHORT, RUNTIME_EXECUTION_ERROR, SUCCESS, RUNTIME_CLOSED), codes);
        assertEquals(1, errors.size());
        assertEquals("boom", errors.getFirst().getMessage());
    }

    @Test void aBusinessFailureIsAnExecutionButOnlyAnExceptionCountsAsFailed() {
        GameRuntime runtime = observed();
        Dispatcher dispatcher = Dispatcher.builder(runtime).register(List.of(new Shop())).build();
        List<Integer> codes = new CopyOnWriteArrayList<>();
        Consumer<HandleResult> answer = result -> codes.add(result.code());
        dispatcher.dispatch(PLAYER_ONE, new Buy(1), answer);
        dispatcher.dispatch(PLAYER_ONE, new Buy(2), answer);
        dispatcher.dispatch(PLAYER_ONE, new Broke(1), answer);
        dispatcher.dispatch(PLAYER_ONE, new Boom(1), answer);
        runtime.close();

        assertEquals(List.of(0, 0, GOLD_SHORT, RUNTIME_EXECUTION_ERROR), codes);
        assertEquals(4, executed(PLAYER));
        assertEquals(1, backend.count("managame.runtime.tasks.failed", "domain", "1"));
    }

    @Test void aVirtualThreadDomainRegistersSixMetersAndSuccessUpdatesOneCounter() {
        List<String> updates = new CopyOnWriteArrayList<>();
        Backend recording = new Backend() {
            @Override public Counter counter(String name, String... tags) {
                Counter counter = super.counter(name, tags);
                return amount -> {
                    updates.add(name);
                    counter.increment(amount);
                };
            }
        };
        try (GameRuntime runtime = GameRuntime.builder().businessIdDomains(List.of(PLAYER)).domain(PLAYER, RouteExecutors.virtualThreads()).metrics(recording).build()) {
            Dispatcher dispatcher = Dispatcher.builder(runtime).register(List.of(new Shop())).build();
            dispatcher.dispatch(PLAYER_ONE, new Buy(1), result -> {});
            assertEquals(Set.of("managame.runtime.tasks.pending[domain, 1]", "managame.runtime.routes.max_pending[domain, 1]"),
                    recording.gauges.keySet());
        }
        assertEquals(Set.of("managame.runtime.tasks.executed[domain, 1]", "managame.runtime.tasks.failed[domain, 1]",
                "managame.runtime.tasks.refused[domain, 1]", "managame.runtime.timer.skipped[domain, 1]"), recording.counts.keySet());
        assertEquals(List.of("managame.runtime.tasks.executed"), updates);
        assertTrue(recording.gauges.isEmpty());
    }

    @Test void slowTaskLoggingKeepsCountsWithoutRegisteringTimers() {
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads())
                .metrics(backend).slowTask(Duration.ofSeconds(1)).errorHandler((context, cause) -> {}).build()) {
            runtime.execute(PLAYER_ONE, context -> {});
            runtime.execute(PLAYER_ONE, context -> { throw new IllegalStateException("boom"); });
            assertEquals(2, backend.gauges.size());
        }
        assertEquals(2, executed(PLAYER));
        assertEquals(1, backend.count("managame.runtime.tasks.failed", "domain", "1"));
        assertTrue(backend.gauges.isEmpty());
    }

    @Test void aRequestAndItsContinuationCountAsTwoExecutions() throws Exception {
        GameRuntime runtime = observed();
        Shop shop = new Shop();
        Dispatcher dispatcher = Dispatcher.builder(runtime).register(List.of(shop)).build();
        List<Object> answers = new CopyOnWriteArrayList<>();
        dispatcher.dispatch(PLAYER_ONE, new Later(1), result -> answers.add(result.data()));
        assertTrue(shop.holding.await(5, TimeUnit.SECONDS));
        runtime.execute(shop.held.get(), request -> request.reply("done"));
        runtime.close();

        assertEquals(List.of("done"), answers);
        assertEquals(2, executed(PLAYER), "the handler, then its continuation");
    }

    record Ask(long other) {}

    /** Asks another server and keeps the way back for its answer. */
    @Domain(PLAYER)
    static class Asker {
        private final GameRuntime runtime;
        final AtomicReference<Continuation> back = new AtomicReference<>();
        final CountDownLatch asked = new CountDownLatch(1);

        Asker(GameRuntime runtime) { this.runtime = runtime; }

        @HandleMethod void ask(HandleContext request, Ask ask) {
            back.set(runtime.continuation());
            asked.countDown();
        }
    }

    @Test void aContinuationCountsInItsOriginalDomain() throws Exception {
        GameRuntime runtime = observed();
        Asker asker = new Asker(runtime);
        Dispatcher dispatcher = Dispatcher.builder(runtime).register(List.of(asker)).build();
        List<Object> answers = new CopyOnWriteArrayList<>();
        dispatcher.dispatch(PLAYER_ONE, new Ask(2), result -> answers.add(result.data()));
        assertTrue(asker.asked.await(5, TimeUnit.SECONDS));
        asker.back.get().execute(context -> ((HandleContext) context).reply("answered"));
        runtime.close();

        assertEquals(List.of("answered"), answers);
        assertEquals(2, executed(PLAYER), "the handler, then what came back");
    }

    record Visit(long other) {}

    @Domain(PLAYER)
    static class Visitor {
        private final GameRuntime runtime;

        Visitor(GameRuntime runtime) { this.runtime = runtime; }

        @HandleMethod void visit(HandleContext request, Visit visit) {
            runtime.call(GameContext.of(PLAYER, visit.other()), () -> "seen", request::reply);
        }
    }

    @Test void aCallWithinOneDomainCountsBothSteps() {
        GameRuntime runtime = observed();
        Dispatcher dispatcher = Dispatcher.builder(runtime).register(List.of(new Visitor(runtime))).build();
        List<Object> answers = new CopyOnWriteArrayList<>();
        dispatcher.dispatch(PLAYER_ONE, new Visit(2), result -> answers.add(result.data()));
        runtime.close();

        assertEquals(List.of("seen"), answers);
        assertEquals(3, executed(PLAYER), "the handler and its two steps");
    }

    @Test void aCrossDomainCallCountsEachStepWhereItRuns() {
        GameRuntime runtime = GameRuntime.builder().businessIdDomains(List.of(PLAYER)).domain(PLAYER, RouteExecutors.virtualThreads())
                .domain(WORLD, RouteExecutors.virtualThreads()).metrics(backend).build();
        List<Long> visited = new CopyOnWriteArrayList<>();
        runtime.execute(PLAYER_ONE, context -> runtime.call(WORLD, 2, id -> id).then(visited::add));
        runtime.close();
        assertEquals(List.of(2L), visited);
        assertEquals(2, executed(PLAYER), "request and result");
        assertEquals(1, executed(WORLD), "target");
    }

    @Domain(value = PLAYER, routeKey = 1)
    static class Subscriber {
        @EventMethod void on(Buy event) {}
    }

    static class Jobs {
        final CountDownLatch ran = new CountDownLatch(1);

        @Cron(value = "* * * * * *", domain = PLAYER, routeKey = 1) void tick() { ran.countDown(); }
    }

    @Test void subscribersAndTimersCountInTheirDomain() throws Exception {
        GameRuntime runtime = observed();
        EventBus.builder(runtime).register(List.of(new Subscriber())).build().publish(new Buy(1));
        Jobs jobs = new Jobs();
        CountDownLatch fired = new CountDownLatch(1);
        try (GameTimer timer = new GameTimer(runtime)) {
            timer.register(List.of(jobs));
            timer.after(PLAYER_ONE, Duration.ofMillis(1), context -> fired.countDown());
            assertTrue(jobs.ran.await(5, TimeUnit.SECONDS));
            assertTrue(fired.await(5, TimeUnit.SECONDS));
        }
        runtime.close();

        assertTrue(executed(PLAYER) >= 3, "subscriber, timer and at least one cron firing");
    }

    @Domain(value = PLAYER, routeKey = 1)
    static class Admin {
        @HttpMethod("/ok") String ok(String body) { return "done"; }
        @HttpMethod("/refused") HttpResult refused(String body) { return HttpResult.fail(GOLD_SHORT, "short of gold"); }
    }

    /** An exchange with no connection behind it. */
    private record Exchange(FullHttpRequest request, String path) implements HttpExchange {
        @Override public boolean respond(FullHttpResponse response) {
            response.release();
            return true;
        }

        @Override public SocketAddress remoteAddress() { return null; }
    }

    @Test void httpRequestsCountInTheirDomain() {
        GameRuntime runtime = observed();
        HttpRoutes routes = HttpRoutes.builder(runtime).register(List.of(new Admin())).build();
        for (String path : List.of("/ok", "/refused")) {
            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, io.netty.handler.codec.http.HttpMethod.POST, path);
            routes.handle(new Exchange(request, path));
            request.release();
        }
        runtime.close();

        assertEquals(2, executed(PLAYER));
        assertEquals(0, backend.count("managame.runtime.tasks.failed", "domain", "1"));
    }

    @Test void entriesLogBrokenRefusalCallbacksButNotOrdinaryRefusals() throws Exception {
        Logger logger = Logger.getLogger("cn.managame.runtime");
        BlockingQueue<GameRuntimeException> errors = new LinkedBlockingQueue<>();
        Handler capture = new Handler() {
            @Override public void publish(LogRecord record) {
                if (record.getLevel() == Level.SEVERE && record.getThrown() instanceof GameRuntimeException refused)
                    errors.add(refused);
            }
            @Override public void flush() {}
            @Override public void close() {}
        };
        logger.addHandler(capture);
        try (GameRuntime runtime = observed(); GameTimer timer = new GameTimer(runtime)) {
            Dispatcher dispatcher = Dispatcher.builder(runtime).register(List.of(new Shop())).build();
            HttpRoutes routes = HttpRoutes.builder(runtime).register(List.of(new Admin())).build();
            runtime.shutdown();
            dispatcher.dispatch(PLAYER_ONE, new Buy(1), result -> {});
            assertTrue(errors.isEmpty());

            var reply = new IllegalStateException("reply failed");
            dispatcher.dispatch(PLAYER_ONE, new Buy(1), result -> { throw reply; });
            assertEquals(1, errors.size());
            assertEquals(List.of(reply), List.of(errors.remove().getSuppressed()));

            var send = new IllegalStateException("send failed");
            FullHttpRequest request = new DefaultFullHttpRequest(HttpVersion.HTTP_1_1, io.netty.handler.codec.http.HttpMethod.POST, "/ok");
            try {
                routes.handle(new HttpExchange() {
                    @Override public FullHttpRequest request() { return request; }
                    @Override public String path() { return "/ok"; }
                    @Override public SocketAddress remoteAddress() { return null; }
                    @Override public boolean respond(FullHttpResponse response) {
                        response.release();
                        throw send;
                    }
                });
                assertEquals(1, request.refCnt());
                assertEquals(1, errors.size());
                assertEquals(List.of(send), List.of(errors.remove().getSuppressed()));
            } finally {
                request.release();
            }

            var cleanup = new IllegalStateException("cleanup failed");
            timer.after(PLAYER_ONE, Duration.ZERO, new GameTask<GameContext>() {
                @Override public void run(GameContext context) { throw new AssertionError(); }
                @Override public void refused(GameContext context) { throw cleanup; }
            });
            GameRuntimeException refused = errors.poll(5, TimeUnit.SECONDS);
            assertNotNull(refused);
            assertEquals(RUNTIME_CLOSED, refused.errorCode());
            assertEquals(List.of(cleanup), List.of(refused.getSuppressed()));
            assertTrue(errors.isEmpty());
        } finally {
            logger.removeHandler(capture);
        }
    }

    private static Handler capture(List<String> logged) {
        return new Handler() {
            @Override public void publish(LogRecord record) { logged.add(record.getMessage()); }
            @Override public void flush() {}
            @Override public void close() {}
        };
    }

    @Test void aSlowQueueWarnsAtStartOncePerDomainEvenWithSlowTaskLoggingOff() throws Exception {
        Logger logger = Logger.getLogger("cn.managame.runtime");
        List<String> logged = new CopyOnWriteArrayList<>();
        Handler capture = capture(logged);
        CountDownLatch running = new CountDownLatch(2), release = new CountDownLatch(1);
        logger.addHandler(capture);
        try (GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads())
                .domain(WORLD, RouteExecutors.striped(1)).slowQueue(Duration.ofMillis(50)).build()) {
            try {
                for (int domain : List.of(PLAYER, WORLD))
                    runtime.execute(GameContext.of(domain, 7, (byte) 2, 9), context -> {
                        running.countDown();
                        release.await();
                    });
                assertTrue(running.await(5, TimeUnit.SECONDS));
                for (int domain : List.of(PLAYER, WORLD))
                    for (int i = 0; i < 3; i++)
                        runtime.execute(GameContext.of(domain, 7, (byte) 2, 9), context -> logged.add("ran " + domain));
                Thread.sleep(80);
            } finally {
                release.countDown();
            }
        } finally {
            logger.removeHandler(capture);
        }
        for (int domain : List.of(PLAYER, WORLD)) {
            List<String> warnings = logged.stream().filter(line -> line.startsWith("Slow queue; domain=" + domain)).toList();
            assertEquals(1, warnings.size(), logged.toString());
            String warning = warnings.getFirst();
            assertTrue(warning.contains("routeKey=7, businessType=2, businessId=9, wait="), warning);
            assertTrue(logged.indexOf(warning) < logged.indexOf("ran " + domain));
            assertEquals(3, logged.stream().filter(line -> line.equals("ran " + domain)).count());
        }
        assertFalse(logged.stream().anyMatch(line -> line.startsWith("Slow task")));
    }

    @Test void aSlowTaskIsLoggedWithItsRouteAndTimingsEvenWithoutMetrics() {
        Logger logger = Logger.getLogger("cn.managame.runtime");
        List<String> logged = new CopyOnWriteArrayList<>();
        Handler capture = capture(logged);
        logger.addHandler(capture);
        try {
            GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.striped(1)).slowTask(Duration.ofMillis(1)).build();
            runtime.execute(GameContext.of(PLAYER, 7, (byte) 2, 9), context -> Thread.sleep(5));
            runtime.close();
        } finally {
            logger.removeHandler(capture);
        }
        assertTrue(logged.stream().anyMatch(line -> line.contains("Slow task") && line.contains("wait=") && line.contains("run=")
                && line.contains("domain=1") && line.contains("routeKey=7") && line.contains("businessType=2") && line.contains("businessId=9")), logged.toString());
    }

    @Test void slowTaskAndQueueThresholdsMustBePositive() {
        assertThrows(IllegalArgumentException.class, () -> GameRuntime.builder().slowTask(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> GameRuntime.builder().slowQueue(Duration.ZERO));
        assertThrows(IllegalArgumentException.class, () -> GameRuntime.builder().slowQueue(Duration.ofNanos(-1)));
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertTrue(System.nanoTime() < deadline, "timed out");
            Thread.sleep(1);
        }
    }
}
