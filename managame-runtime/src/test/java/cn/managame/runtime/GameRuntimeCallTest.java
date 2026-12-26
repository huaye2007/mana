package cn.managame.runtime;

import static cn.managame.FrameworkErrorCodes.ROUTE_EXECUTOR_CLOSED;
import static cn.managame.FrameworkErrorCodes.RUNTIME_EXECUTION_ERROR;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.runtime.annotation.Domain;
import cn.managame.runtime.annotation.HandleMethod;
import cn.managame.runtime.dispatch.Dispatcher;
import cn.managame.runtime.dispatch.HandleContext;
import cn.managame.runtime.dispatch.HandleResult;
import cn.managame.runtime.executor.RouteExecutor;
import cn.managame.runtime.executor.RouteExecutors;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GameRuntimeCallTest {
    private static final int PLAYER = 1, NOT_ENOUGH = 10_001, INVALID_TARGET = 10_002, LOOKUP_FAILED = 10_003;
    private static final GameContext ME = GameContext.of(PLAYER, 1, (byte) 1, 1), OTHER = GameContext.of(PLAYER, 2, (byte) 1, 2);

    record Trade(long with, boolean has) {}
    record Visit(GameContext target, boolean explicit) {}
    record Lookup(RuntimeException failure) {}
    record Broken() {}
    record BrokenAfter() {}

    private final BlockingQueue<HandleResult> answers = new LinkedBlockingQueue<>();
    private final List<Throwable> errors = new CopyOnWriteArrayList<>();
    private final List<String> ran = new CopyOnWriteArrayList<>();
    private GameRuntime runtime;

    /** As the game writes a trade: take on the other player's route, then finish on this one. */
    @Domain(PLAYER)
    class Trades {
        @HandleMethod void trade(HandleContext request, Trade trade) {
            runtime.call(PLAYER, trade.with(), id -> takeItem(id, trade))
                    .then(taken -> finishTrade(request, taken));
        }

        private boolean takeItem(long id, Trade trade) {
            assertEquals(trade.with(), id);
            assertEquals(GameContext.of(PLAYER, id), Context.current());
            return trade.has();
        }

        private void finishTrade(HandleContext request, boolean taken) {
            assertSame(request, Context.current());
            if (!taken) request.fail(NOT_ENOUGH);
            else request.reply("traded");
        }

        @HandleMethod void visit(HandleContext request, Visit visit) {
            GameContext target = visit.target();
            try {
                if (visit.explicit()) runtime.call(target, () -> ran.add("visit"), request::reply);
                else runtime.call(target.domain(), target.routeKey(), id -> ran.add("visit")).then(request::reply);
            } catch (IllegalArgumentException invalid) {
                request.fail(INVALID_TARGET);
            }
        }

        @HandleMethod void broken(HandleContext request, Broken broken) {
            runtime.call(PLAYER, 2, id -> { throw new IllegalStateException("on the other route"); })
                    .then(value -> ran.add("then"));
        }

        @HandleMethod void lookup(HandleContext request, Lookup lookup) {
            runtime.call(PLAYER, 2, id -> { throw lookup.failure(); })
                    .then(request::reply, cause -> {
                        assertSame(request, Context.current());
                        assertSame(lookup.failure(), cause);
                        ran.add("failure");
                        request.fail(LOOKUP_FAILED);
                    });
        }

        @HandleMethod void brokenAfter(HandleContext request, BrokenAfter broken) {
            runtime.call(OTHER, () -> 1, value -> { throw new IllegalStateException("back here"); });
        }
    }

    private Dispatcher start(RouteExecutor executor, List<TaskInterceptor> interceptors) {
        runtime = GameRuntime.builder().businessIdDomains(List.of(PLAYER)).domain(PLAYER, executor).errorHandler((context, cause) -> errors.add(cause)).intercept(interceptors).build();
        return Dispatcher.builder(runtime).register(List.of(new Trades())).build();
    }

    private HandleResult answer() throws InterruptedException {
        HandleResult result = answers.poll(5, TimeUnit.SECONDS);
        assertNotNull(result, "the request was not answered");
        return result;
    }

    @AfterEach void stop() { runtime.close(); }

    @Test void theResultComesBackOnTheCallersRouteOnAVirtualThreadRoute() throws Exception {
        Dispatcher dispatcher = start(RouteExecutors.virtualThreads(), List.of());
        dispatcher.dispatch(ME, new Trade(2, true), answers::add);
        assertEquals("traded", answer().data());
        dispatcher.dispatch(ME, new Trade(2, false), answers::add);
        assertEquals(NOT_ENOUGH, answer().code());
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test void itIsTheSameOnPlatformThreads() throws Exception {
        Dispatcher dispatcher = start(RouteExecutors.striped(2), List.of());
        dispatcher.dispatch(ME, new Trade(2, true), answers::add);
        assertEquals("traded", answer().data());
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test void onOneThreadTheStepsDoNotWaitForEachOther() throws Exception {
        Dispatcher dispatcher = start(RouteExecutors.striped(1), List.of());
        dispatcher.dispatch(ME, new Trade(2, true), answers::add);
        assertEquals("traded", answer().data(), "a blocking wait here would never end");
    }

    @Test void theOriginalCallStillUsesTheSuppliedContext() {
        start(RouteExecutors.striped(1), List.of());
        runtime.execute(ME, context -> runtime.call(OTHER, () -> {
            assertSame(OTHER, Context.current());
            return Context.current().businessId();
        }, id -> {
            assertSame(ME, Context.current());
            ran.add("visited " + id);
        }));
        runtime.close();
        assertEquals(List.of("visited 2"), ran);
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void invalidRoutesLeaveTheRequestForTheCallerToAnswer(boolean virtual) throws Exception {
        Dispatcher dispatcher = start(virtual ? RouteExecutors.virtualThreads() : RouteExecutors.striped(1), List.of());
        for (GameContext target : List.of(GameContext.of(PLAYER, 0), GameContext.of(99, 2))) {
            for (Visit visit : List.of(new Visit(target, false), new Visit(target, true))) {
                dispatcher.dispatch(ME, visit, answers::add);
                assertEquals(INVALID_TARGET, answer().code(), visit::toString);
            }
        }
        runtime.close();
        assertTrue(answers.isEmpty());
        assertTrue(ran.isEmpty());
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test void thenSubmitsTheCallOnlyOnce() {
        start(RouteExecutors.striped(1), List.of());
        runtime.execute(ME, context -> {
            assertThrows(IllegalArgumentException.class, () -> runtime.call(99, 2, id -> id));
            assertThrows(IllegalArgumentException.class, () -> runtime.call(PLAYER, 0, id -> id));
            assertThrows(IllegalArgumentException.class, () -> runtime.call(GameContext.of(PLAYER, 0), () -> 1, value -> ran.add("invalid")));
            assertThrows(NullPointerException.class, () -> runtime.call(PLAYER, 2, null));
            runtime.call(PLAYER, 2, id -> ran.add("unused"));
            var call = runtime.call(PLAYER, 2, id -> ran.add("take"));
            assertThrows(NullPointerException.class, () -> call.then(null));
            assertThrows(NullPointerException.class, () -> call.then(null, errors::add));
            assertThrows(NullPointerException.class, () -> call.then(taken -> {}, null));
            call.then(taken -> ran.add("finish"));
            assertThrows(IllegalStateException.class, () -> call.then(taken -> ran.add("again")));
            assertThrows(IllegalStateException.class, () -> call.then(taken -> {}, errors::add));
        });
        runtime.close();
        assertEquals(List.of("take", "finish"), ran);
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test void overlappingCallsKeepTheirOwnKeyResultAndCaller() {
        start(RouteExecutors.striped(2), List.of());
        for (long key : List.of(Long.MAX_VALUE, -9L, 3L)) {
            GameContext caller = GameContext.of(PLAYER, key + 1);
            runtime.execute(caller, context -> runtime.call(PLAYER, key, id -> {
                assertEquals(key, id);
                assertEquals(key, Context.current().routeKey());
                return id == 3 ? null : Long.toString(id);
            }).then(result -> {
                assertSame(caller, Context.current());
                ran.add(key + "=" + result);
            }));
        }
        runtime.close();
        assertEquals(List.of("-9=-9", "3=null", Long.MAX_VALUE + "=" + Long.MAX_VALUE), ran.stream().sorted().toList());
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test void evenOnTheSameRouteBothTasksJoinTheQueueInOrder() {
        start(RouteExecutors.striped(1), List.of());
        runtime.execute(ME, context -> {
            runtime.call(PLAYER, context.routeKey(), id -> ran.add("take"))
                    .then(taken -> ran.add("finish"));
            runtime.execute(ME, next -> ran.add("already queued"));
            ran.add("caller");
        });
        runtime.close();
        assertEquals(List.of("caller", "take", "already queued", "finish"), ran);
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test void anotherContextCannotSubmitTheCall() {
        start(RouteExecutors.striped(1), List.of());
        runtime.execute(ME, context -> {
            var call = runtime.call(PLAYER, 2, id -> ran.add("take"));
            runtime.execute(OTHER, other -> {
                assertThrows(IllegalStateException.class, () -> call.then(taken -> ran.add("finish")));
                ran.add("refused");
            });
        });
        runtime.close();
        assertEquals(List.of("refused"), ran);
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test void anExceptionOnTheTargetRouteFailsTheRequestAndSkipsTheCallback() throws Exception {
        Dispatcher dispatcher = start(RouteExecutors.virtualThreads(), List.of());
        dispatcher.dispatch(ME, new Broken(), answers::add);
        assertEquals(RUNTIME_EXECUTION_ERROR, answer().code());
        runtime.close();
        assertTrue(ran.isEmpty());
        assertEquals("on the other route", errors.getFirst().getMessage(), "and goes to the error handler");
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void theCallerHandlesTheTargetExceptionOnItsOwnRoute(boolean virtual) throws Exception {
        List<Throwable> intercepted = new CopyOnWriteArrayList<>();
        TaskInterceptor observer = new TaskInterceptor() {
            @Override public void after(Context context, Throwable failure) {
                if (context.routeKey() == 2) intercepted.add(failure);
            }
        };
        Dispatcher dispatcher = start(virtual ? RouteExecutors.virtualThreads() : RouteExecutors.striped(1), List.of(observer));
        var failure = new IllegalStateException("lookup failed");
        dispatcher.dispatch(ME, new Lookup(failure), answers::add);
        runtime.close();
        assertEquals(LOOKUP_FAILED, answer().code());
        assertTrue(answers.isEmpty());
        assertEquals(List.of("failure"), ran);
        assertEquals(List.of(failure), intercepted);
        assertEquals(List.of(failure), errors);
    }

    @Test void aNullResultAndAnExceptionInOnResultDoNotInvokeOnFailure() {
        start(RouteExecutors.striped(1), List.of());
        var failure = new IllegalStateException("onResult failed");
        runtime.execute(ME, context -> runtime.call(PLAYER, 2, id -> null).then(value -> {
            ran.add("result=" + value);
            throw failure;
        }, cause -> ran.add("failure")));
        runtime.close();
        assertEquals(List.of("result=null"), ran);
        assertEquals(List.of(failure), errors);
    }

    @Test void evenOnTheSameRouteOnFailureIsASeparateTaskAndCanItselfFail() {
        start(RouteExecutors.striped(1), List.of());
        var target = new IllegalStateException("target failed");
        var callback = new IllegalStateException("onFailure failed");
        runtime.execute(ME, context -> {
            runtime.call(PLAYER, context.routeKey(), id -> { throw target; }).then(value -> ran.add("result"), cause -> {
                assertSame(context, Context.current());
                assertSame(target, cause);
                ran.add("failure");
                throw callback;
            });
            runtime.execute(context, next -> ran.add("already queued"));
        });
        runtime.close();
        assertEquals(List.of("already queued", "failure"), ran);
        assertEquals(List.of(target, callback), errors);
    }

    @Test void aClosedReturnRouteCannotHideTheTargetFailure() {
        // A custom executor with the default pending() can still be running when the caller's route closes.
        record Unreported(RouteExecutor worker) implements RouteExecutor {
            @Override public void execute(long key, Runnable task) { worker.execute(key, task); }
            @Override public void handOn(long key, Runnable task) { worker.handOn(key, task); }
            @Override public void shutdown() { worker.shutdown(); }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
                return worker.awaitTermination(timeout, unit);
            }
        }
        RouteExecutor caller = RouteExecutors.striped(1);
        runtime = GameRuntime.builder().domain(PLAYER, caller).domain(2, new Unreported(RouteExecutors.striped(1)))
                .errorHandler((context, cause) -> errors.add(cause)).build();
        var original = new IllegalStateException("lookup failed");
        runtime.execute(ME, context -> runtime.call(2, 1, key -> {
            assertDoesNotThrow(() -> assertTrue(caller.awaitTermination(5, TimeUnit.SECONDS)));
            throw original;
        }).then(value -> ran.add("result"), cause -> ran.add("failure")));
        runtime.close();
        assertTrue(ran.isEmpty());
        assertEquals(List.of(original), errors);
        assertEquals(1, original.getSuppressed().length);
        assertEquals(ROUTE_EXECUTOR_CLOSED, ((GameRuntimeException) original.getSuppressed()[0]).errorCode());
    }

    @Test void aBrokenReplyCannotHideTheTargetFailure() {
        Dispatcher dispatcher = start(RouteExecutors.striped(2), List.of());
        IllegalArgumentException reply = new IllegalArgumentException("reply failed");
        dispatcher.dispatch(ME, new Broken(), result -> { throw reply; });
        runtime.close();
        assertEquals(1, errors.size());
        Throwable cause = errors.getFirst();
        assertEquals("on the other route", cause.getMessage());
        assertEquals(List.of(reply), List.of(cause.getSuppressed()));
        assertTrue(ran.isEmpty());
    }

    @Test void aSecondStepThatThrowsFailsTheRequest() throws Exception {
        Dispatcher dispatcher = start(RouteExecutors.virtualThreads(), List.of());
        dispatcher.dispatch(ME, new BrokenAfter(), answers::add);
        assertEquals(RUNTIME_EXECUTION_ERROR, answer().code());
    }

    @Test void refusalOnTheTargetRouteFailsTheRequest() throws Exception {
        TaskInterceptor notOnTheOtherRoute = new TaskInterceptor() {
            @Override public boolean before(Context context) { return context.routeKey() != 2; }
        };
        Dispatcher dispatcher = start(RouteExecutors.virtualThreads(), List.of(notOnTheOtherRoute));
        dispatcher.dispatch(ME, new Trade(2, true), answers::add);
        assertEquals(RUNTIME_EXECUTION_ERROR, answer().code());
        dispatcher.dispatch(ME, new Lookup(new IllegalStateException()), answers::add);
        assertEquals(RUNTIME_EXECUTION_ERROR, answer().code());
        runtime.close();
        assertTrue(ran.isEmpty());
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test void aFullRouteDoesNotRefuseEitherStep() throws Exception {
        Dispatcher dispatcher = start(RouteExecutors.virtualThreads(1, Duration.ofSeconds(60)), List.of());
        CountDownLatch running = new CountDownLatch(1), release = new CountDownLatch(1);
        runtime.execute(OTHER, context -> {
            running.countDown();
            release.await();
        });
        assertTrue(running.await(5, TimeUnit.SECONDS));
        runtime.execute(OTHER, context -> {});   // the other route is now full
        assertThrows(GameRuntimeException.class, () -> runtime.execute(OTHER, context -> {}));
        dispatcher.dispatch(ME, new Trade(2, true), answers::add);
        release.countDown();
        assertEquals("traded", answer().data());
    }

    @Test void aTaskThatIsNoRequestHasNothingToFail() throws Exception {
        start(RouteExecutors.virtualThreads(), List.of());
        CountDownLatch handled = new CountDownLatch(1);
        runtime.execute(ME, context -> runtime.call(OTHER, () -> {
            handled.countDown();
            throw new IllegalStateException("no one to answer");
        }, value -> ran.add("then")));
        assertTrue(handled.await(5, TimeUnit.SECONDS));
        runtime.close();
        assertTrue(ran.isEmpty());
        assertEquals("no one to answer", errors.getFirst().getMessage());
    }

    @Test void itIsForGameTasks() {
        start(RouteExecutors.virtualThreads(), List.of());
        assertThrows(IllegalStateException.class, () -> runtime.call(OTHER, () -> 1, value -> {}));
        assertThrows(IllegalStateException.class, () -> runtime.call(PLAYER, 2, id -> id));
    }
}
