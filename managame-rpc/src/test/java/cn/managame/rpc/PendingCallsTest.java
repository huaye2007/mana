package cn.managame.rpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.netty.buffer.Unpooled;
import io.netty.util.HashedWheelTimer;
import io.netty.util.Timeout;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/** The table of waiting calls on its own: ids, the limit, and ending each call once. */
class PendingCallsTest {
    private static Call call(PendingCalls calls, RpcCallback callback) {
        return new Call(calls, RpcRequest.of(1, Unpooled.EMPTY_BUFFER), callback, 0, Long.MAX_VALUE);
    }

    private static Call call(PendingCalls calls) { return call(calls, (request, response) -> {}); }

    @Test void callsGetIdsOfTheirOwnAndAreTakenOutOnce() {
        PendingCalls calls = new PendingCalls(4, new AtomicInteger(), code -> {});
        Call first = call(calls), second = call(calls);
        assertTrue(calls.add(first));
        assertTrue(calls.add(second));
        assertEquals(1, first.id);
        assertEquals(2, second.id);
        assertEquals(2, calls.size());
        assertSame(first, calls.remove(1));
        assertNull(calls.remove(1), "ended already");
        assertNull(calls.remove(7), "an id never handed out");
        assertFalse(calls.remove(first));
        assertTrue(calls.remove(second));
        assertEquals(0, calls.size());
    }

    @Test void theLimitHoldsAndIdsSkipTakenSlots() {
        PendingCalls calls = new PendingCalls(3, new AtomicInteger(), code -> {});
        Call stuck = call(calls);
        calls.add(stuck);
        for (int i = 0; i < 2; i++) assertTrue(calls.add(call(calls)));
        assertFalse(calls.add(call(calls)), "three wait already");
        calls.remove(2);
        calls.remove(3);
        int last = 3;
        boolean skipped = false;
        for (int i = 0; i < 32; i++) {
            Call call = call(calls);
            assertTrue(calls.add(call));
            assertTrue(call.id > last);
            if (call.id != last + 1) skipped = true;
            assertNull(calls.remove(last));
            assertSame(call, calls.remove(call.id));
            last = call.id;
        }
        assertTrue(skipped, "the waiting call's slot was skipped");
        assertSame(stuck, calls.remove(1));
    }

    @Test void reusingTheLastPermitDoesNotScanEveryWaitingCall() {
        PendingCalls calls = new PendingCalls(4096, new AtomicInteger(), code -> {});
        for (int i = 0; i < 4095; i++) assertTrue(calls.add(call(calls)));
        int last = 0;
        for (int i = 0; i < 4096; i++) {
            Call call = call(calls);
            assertTrue(calls.add(call));
            assertTrue(calls.remove(call));
            last = call.id;
        }
        assertTrue(last < 4096 * 5, "too many slot probes: " + last);
        assertEquals(4095, calls.size());
    }

    @Test void aCallDrainedBeforeTimeoutRegistrationCancelsItsLateTimeout() {
        PendingCalls calls = new PendingCalls(1, new AtomicInteger(), code -> {});
        AtomicInteger callbacks = new AtomicInteger();
        Call call = call(calls, (request, response) -> callbacks.incrementAndGet());
        HashedWheelTimer timer = new HashedWheelTimer();
        try {
            assertTrue(calls.add(call));
            calls.failAll(77);
            Timeout timeout = timer.newTimeout(call, 1, TimeUnit.HOURS);
            call.setTimeout(timeout);
            assertTrue(timeout.isCancelled());
            assertEquals(1, callbacks.get());
            assertEquals(0, calls.size());

            Call next = call(calls);
            assertTrue(calls.add(next));
            Timeout active = timer.newTimeout(next, 1, TimeUnit.HOURS);
            next.setTimeout(active);
            assertFalse(active.isCancelled());
            calls.failAll(77);
            assertTrue(active.isCancelled());
        } finally {
            timer.stop();
        }
    }

    @Test void failAllEndsEveryCallWithTheCode() {
        List<Integer> heard = new ArrayList<>();
        PendingCalls calls = new PendingCalls(8, new AtomicInteger(), heard::add);
        List<Integer> codes = new ArrayList<>();
        for (int i = 0; i < 5; i++) calls.add(call(calls, (request, response) -> codes.add(response.code())));
        calls.failAll(77);
        assertEquals(List.of(77, 77, 77, 77, 77), codes);
        assertEquals(codes, heard, "each failure is heard");
        assertEquals(0, calls.size());
    }

    /** Callers add and take out their calls while answers take them out by id and failAll empties the table: each call ends once. */
    @Test void everyCallEndsOnceUnderContention() throws Exception {
        PendingCalls calls = new PendingCalls(64, new AtomicInteger(), code -> {});
        Set<Integer> ended = ConcurrentHashMap.newKeySet();
        AtomicInteger twice = new AtomicInteger(), made = new AtomicInteger();
        RpcCallback record = (request, response) -> { if (!ended.add(response.requestId())) twice.incrementAndGet(); };
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 4; t++) {
            threads.add(Thread.ofPlatform().start(() -> {
                for (int i = 0; i < 50_000; i++) {
                    Call call = call(calls, record);
                    if (!calls.add(call)) continue;
                    made.incrementAndGet();
                    if (i % 2 == 0 && calls.remove(call)) call.fail(1);
                }
            }));
        }
        threads.add(Thread.ofPlatform().start(() -> { // answers, by id
            for (int id = 1; id < 200_000; id++) {
                Call call = calls.remove(id);
                if (call != null) call.fail(2);
            }
        }));
        for (Thread thread : threads) thread.join();
        calls.failAll(3);
        assertEquals(0, twice.get());
        assertEquals(0, calls.size());
        assertEquals(made.get(), ended.size());
    }
}
