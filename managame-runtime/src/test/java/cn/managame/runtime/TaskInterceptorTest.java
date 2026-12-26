package cn.managame.runtime;

import static cn.managame.FrameworkErrorCodes.RUNTIME_EXECUTION_ERROR;
import static cn.managame.FrameworkErrorCodes.SUCCESS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.Metadata;
import cn.managame.MetadataKey;
import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.annotation.EventMethod;
import cn.managame.runtime.annotation.HandleMethod;
import cn.managame.runtime.dispatch.Dispatcher;
import cn.managame.runtime.dispatch.HandleContext;
import cn.managame.runtime.event.EventBus;
import cn.managame.runtime.executor.RouteExecutors;
import cn.managame.runtime.timer.GameTimer;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TaskInterceptorTest {
    private static final int PLAYER = 1, LOGIN = 2;
    private static final byte ROLE = 1, MARKER = 99;
    private static final int NOT_LOGGED_IN = 9001, LEVEL_TOO_LOW = 9002;   // the game's own codes

    record Buy(int item) {}
    record Hello() {}
    record Lookup(long playerId) {}
    record Boom() {}
    record Later() {}
    record LevelUp(long playerId) {}
    record Enter() {}
    record Entered(long playerId) {}

    private static final MetadataKey<String> TRACE = MetadataKey.stringKey(1);

    private final List<String> trace = new CopyOnWriteArrayList<>();
    private final BlockingQueue<String> answers = new LinkedBlockingQueue<>();
    private final BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
    private final GameContext role = GameContext.of(0, 0, ROLE, 1001), nobody = GameContext.of(0, 0);
    private GameRuntime runtime;
    private Dispatcher dispatcher;

    @Domain(PLAYER)
    class Shop {
        @HandleMethod(routeKey = "playerId") void lookup(Lookup lookup) { trace.add("lookup"); }
        @HandleMethod void buy(HandleContext context, Buy buy) {
            trace.add("buy");
            context.reply("bought " + buy.item());
        }
        @HandleMethod void boom(Boom boom) { throw new IllegalStateException("boom"); }
        @HandleMethod void later(HandleContext context, Later later) {
            Thread.ofVirtual().start(() -> runtime.execute(context, again -> again.reply("later")));
        }
        @EventMethod(routeKey = "playerId") void levelUp(LevelUp event) { trace.add("event"); }
    }

    @Domain(value = LOGIN, routeKey = 1)
    class Accounts {
        @HandleMethod void hello(HandleContext context, Hello hello) {
            trace.add("hello");
            context.reply("hi");
        }
    }

    /** Records each task it sees, under its name; tasks that only mark a route's end are left out. */
    class Recorder implements TaskInterceptor {
        private final String name;

        Recorder(String name) { this.name = name; }

        @Override public boolean before(Context context) {
            if (context.businessType() != MARKER)
                trace.add(name + " before " + context.domain() + ":" + context.routeKey() + (Context.current() == context ? "" : " elsewhere"));
            return true;
        }

        @Override public void after(Context context, Throwable failure) {
            if (context.businessType() == MARKER) return;
            trace.add(name + " after" + (failure == null ? "" : " " + failure.getMessage()));
        }
    }

    /** Lets only the login domain's handlers run for a source with no role. */
    static class LoginCheck implements TaskInterceptor {
        @Override public boolean before(Context context) {
            if (context instanceof HandleContext request && context.domain() != LOGIN && context.businessId() == 0) {
                request.fail(NOT_LOGGED_IN);
                return false;
            }
            return true;
        }
    }

    /** Gives every task that came without a trace id one: in one place, whatever the entry. */
    static class Tracer implements TaskInterceptor {
        private final AtomicInteger ids = new AtomicInteger();

        @Override public boolean before(Context context) {
            if (context.businessType() != MARKER && !context.metadata().contains(TRACE)) context.put(TRACE, "t" + ids.incrementAndGet());
            return true;
        }
    }

    @Domain(PLAYER)
    class Door {
        EventBus events;

        /** Starts an event, and answers from the task that continues the request: both go on with the id this task was given. */
        @HandleMethod void enter(HandleContext context, Enter enter) {
            trace.add("enter " + context.metadata().get(TRACE));
            events.publish(new Entered(context.businessId()));
            Thread.ofVirtual().start(() -> runtime.execute(context, again -> again.reply(again.metadata().get(TRACE))));
        }
        @EventMethod(routeKey = "playerId") void entered(GameContext context, Entered event) { trace.add("event " + context.metadata().get(TRACE)); }
    }

    private void start(TaskInterceptor... interceptors) {
        runtime = GameRuntime.builder().businessIdDomains(List.of(PLAYER))
                .domain(PLAYER, RouteExecutors.virtualThreads())
                .domain(LOGIN, RouteExecutors.virtualThreads())
                .intercept(List.of(interceptors))
                .errorHandler((context, cause) -> errors.add(cause)).build();
        dispatcher = Dispatcher.builder(runtime).register(List.of(new Shop(), new Accounts())).build();
    }

    @AfterEach void stop() { runtime.close(); }

    /** Dispatches and waits for the answer, then for the task on the handler's route to end, afters included. */
    private String ask(Context source, Object message) throws InterruptedException {
        dispatcher.dispatch(source, message, result -> {
            if (result.code() != SUCCESS) {
                answers.add("fail " + result.code() + (result.args().length == 0 ? "" : " " + String.join(",", result.args())));
                return;
            }
            trace.add("reply " + result.data());
            answers.add("ok " + result.data());
        });
        String answer = answers.poll(5, TimeUnit.SECONDS);
        if (message instanceof Hello) awaitRoute(LOGIN, 1);
        else awaitRoute(PLAYER, message instanceof Lookup lookup ? lookup.playerId() : source.businessId());
        return answer;
    }

    /** Waits for the tasks given to a route so far, which run one at a time, to end. */
    private void awaitRoute(int domain, long routeKey) throws InterruptedException {
        CountDownLatch ended = new CountDownLatch(1);
        runtime.execute(new GameContext(domain, routeKey, MARKER, 0, Metadata.empty()), _ -> ended.countDown());
        assertTrue(ended.await(5, TimeUnit.SECONDS));
    }

    @Test void interceptorsWrapTheTaskOnItsRoute() throws Exception {
        start(new Recorder("a"), new Recorder("b"));
        assertEquals("ok bought 5", ask(role, new Buy(5)));
        assertEquals(List.of("a before " + PLAYER + ":1001", "b before " + PLAYER + ":1001", "buy", "reply bought 5",
                "b after", "a after"), trace, "befores in order, afters in reverse, an answer given while the task runs first");
    }

    @Test void everyEntryAndEveryContinuationIsATask() throws Exception {
        start(new Recorder("a"));
        EventBus.builder(runtime).register(List.of(new Shop())).build().publish(new LevelUp(7));
        awaitRoute(PLAYER, 7);
        assertEquals(List.of("a before " + PLAYER + ":7", "event", "a after"), trace);

        trace.clear();
        CountDownLatch fired = new CountDownLatch(1);
        try (GameTimer timer = new GameTimer(runtime)) {
            timer.after(GameContext.of(PLAYER, 7), Duration.ofMillis(1), _ -> fired.countDown());
            assertTrue(fired.await(5, TimeUnit.SECONDS));
            awaitRoute(PLAYER, 7);
        }
        assertEquals(List.of("a before " + PLAYER + ":7", "a after"), trace, "a timer's task");

        trace.clear();
        assertEquals("ok later", ask(role, new Later()));
        assertEquals(List.of("a before " + PLAYER + ":1001", "a after", "a before " + PLAYER + ":1001", "reply later", "a after"),
                trace, "the handler's task, then the task that continued the request on its route");
    }

    @Test void whatAnInterceptorPutsIsReadByTheTaskAndByWhatItStarts() throws Exception {
        Door door = new Door();
        runtime = GameRuntime.builder().businessIdDomains(List.of(PLAYER)).domain(PLAYER, RouteExecutors.virtualThreads()).intercept(List.of(new Tracer()))
                .errorHandler((context, cause) -> errors.add(cause)).build();
        dispatcher = Dispatcher.builder(runtime).register(List.of(door)).build();
        door.events = EventBus.builder(runtime).register(List.of(door)).build();

        assertEquals("ok t1", ask(role, new Enter()), "the task that continued the request has the id its first task was given");
        assertEquals(List.of("enter t1", "event t1", "reply t1"), trace, "the handler read it, and the event it published carries it");
        assertTrue(role.metadata().isEmpty(), "the source the message was dispatched with is as it was");

        trace.clear();
        assertEquals("ok t2", ask(role, new Enter()), "the next message has a context of its own, and an id of its own");
        assertEquals(List.of("enter t2", "event t2", "reply t2"), trace);
        assertNull(errors.poll());
    }

    @Test void aBeforeRefusesARequestByReturningFalse() throws Exception {
        TaskInterceptor levelCheck = new TaskInterceptor() {
            @Override public boolean before(Context context) {
                if (context instanceof HandleContext request && context.businessId() == 1002) {
                    request.fail(LEVEL_TOO_LOW, "10");   // the level it needs
                    return false;
                }
                return true;
            }
        };
        start(new Recorder("a"), new LoginCheck(), levelCheck, new Recorder("b"));
        assertEquals("fail " + NOT_LOGGED_IN, ask(nobody, new Lookup(5)));
        assertEquals(List.of("a before " + PLAYER + ":5", "a after"), trace,
                "neither the task nor a later before ran, and the after of the before that returned true did");
        assertEquals("fail " + LEVEL_TOO_LOW + " 10", ask(GameContext.of(0, 0, ROLE, 1002), new Buy(5)));

        trace.clear();
        assertEquals("ok hi", ask(nobody, new Hello()), "the login domain's handlers need no role");
        assertTrue(trace.contains("hello"));
        assertTrue(errors.isEmpty(), "a refusal is an answer, not an error");
    }

    @Test void aRefusedRequestIsAlwaysAnsweredAndARefusedTaskWithNoRequestIsSkipped() throws Exception {
        TaskInterceptor refuseAll = new TaskInterceptor() {
            @Override public boolean before(Context context) { return context.businessType() == MARKER; }
        };
        start(refuseAll);
        assertEquals("fail " + RUNTIME_EXECUTION_ERROR, ask(role, new Buy(5)), "the interceptor left the request unanswered");
        EventBus.builder(runtime).register(List.of(new Shop())).build().publish(new LevelUp(7));
        awaitRoute(PLAYER, 7);
        assertEquals(List.of(), trace, "neither the handler nor the event ran");
        assertTrue(errors.isEmpty(), "a refusal is no error, answered or not");
    }

    @Test void aBeforeThatThrowsIsAnErrorAndKeepsTheTaskFromRunning() throws Exception {
        TaskInterceptor broken = new TaskInterceptor() {
            @Override public boolean before(Context context) {
                if (context.businessType() != MARKER) throw new IllegalStateException("broken");
                return true;
            }
        };
        start(new Recorder("a"), broken, new Recorder("b"));
        assertEquals("fail " + RUNTIME_EXECUTION_ERROR, ask(role, new Buy(5)));
        assertEquals(List.of("a before " + PLAYER + ":1001", "a after broken"), trace);
        assertEquals("broken", errors.poll(5, TimeUnit.SECONDS).getMessage());
    }

    @Test void afterSeesWhatTheTaskThrew() throws Exception {
        start(new Recorder("a"));
        assertEquals("fail " + RUNTIME_EXECUTION_ERROR, ask(role, new Boom()));
        assertEquals("a after boom", trace.getLast());
        assertTrue(errors.poll(5, TimeUnit.SECONDS) instanceof IllegalStateException);
    }

    @Test void aFailingInterceptorFailsTheRequestYetEveryAfterRuns() throws Exception {
        TaskInterceptor failingAfter = new TaskInterceptor() {
            @Override public void after(Context context, Throwable failure) {
                if (context.businessType() != MARKER) throw new IllegalStateException("after");
            }
        };
        start(new Recorder("a"), failingAfter, new Recorder("b"));
        dispatcher.dispatch(role, new Boom(), result -> answers.add(result.code() == SUCCESS ? "ok" : "fail " + result.code()));
        assertEquals("fail " + RUNTIME_EXECUTION_ERROR, answers.poll(5, TimeUnit.SECONDS));
        awaitRoute(PLAYER, 1001);
        assertEquals("a after boom", trace.getLast(), "every after ran, seeing what the task threw");
        Throwable error = errors.poll(5, TimeUnit.SECONDS);
        assertEquals("boom", error.getMessage());
        assertEquals("after", error.getSuppressed()[0].getMessage(), "the after's own failure goes along with it");

        trace.clear();
        assertEquals("ok bought 5", ask(role, new Buy(5)));
        assertEquals("a after", trace.getLast(), "an after sees what the task threw, not what another after did");
        assertEquals("after", errors.poll(5, TimeUnit.SECONDS).getMessage());
        assertNull(answers.poll(100, TimeUnit.MILLISECONDS));
    }
}
