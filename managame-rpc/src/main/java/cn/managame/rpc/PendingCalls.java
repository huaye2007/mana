package cn.managame.rpc;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.IntConsumer;

/**
 * The calls to one peer waiting for their answer, keyed by request id, safe from any thread without locks: a table
 * with spare slots even near the admission limit. Ids count up from 1 and
 * skip 0 and the ids whose slot is still taken, so an id names one call until it ends. Whoever takes a call out of
 * its slot ends it, so each call ends exactly once.
 */
final class PendingCalls {
    /** Hears the code of each call that fails on this node, before its callback does. */
    final IntConsumer failed;
    private final AtomicReferenceArray<Call> slots;
    private final int limit, shift;
    private final AtomicInteger lastId;
    private final AtomicInteger size = new AtomicInteger();

    /** At most {@code limit} calls at a time, at least one. */
    PendingCalls(int limit, AtomicInteger lastId, IntConsumer failed) {
        this.failed = failed;
        this.lastId = lastId;
        this.limit = limit;
        // At most half full for ordinary limits. Keep the largest supported power of two representable.
        int bits = Math.min(30, 33 - Integer.numberOfLeadingZeros(limit - 1));
        shift = 32 - bits;
        slots = new AtomicReferenceArray<>(1 << bits);
    }

    int size() { return size.get(); }

    /** Spread consecutive long-lived calls over the table, so they don't leave a long run of occupied ids. */
    private int slot(int id) { return (id * 0x9e3779b9) >>> shift; }

    /** Gives {@code call} its id and keeps it; false when as many calls as the limit wait already. */
    boolean add(Call call) {
        if (size.incrementAndGet() > limit) {
            size.decrementAndGet();
            return false;
        }
        do {
            call.id = lastId.incrementAndGet();
        } while (call.id == 0 || !slots.compareAndSet(slot(call.id), null, call));
        return true;
    }

    boolean contains(Call call) { return slots.get(slot(call.id)) == call; }

    /** Takes out the call waiting under {@code id}; null when none does, as it ended or the id is unknown. */
    Call remove(int id) {
        int slot = slot(id);
        Call call = slots.get(slot);
        return call != null && call.id == id && removeAt(slot, call) ? call : null;
    }

    /** Takes out {@code call}; false when it ended already. */
    boolean remove(Call call) { return removeAt(slot(call.id), call); }

    private boolean removeAt(int slot, Call call) {
        if (!slots.compareAndSet(slot, call, null)) return false;
        size.decrementAndGet();
        return true;
    }

    /** Take ownership of this batch before invoking any callbacks that can interleave with new calls. */
    List<Call> drain() {
        int count = size.get();
        if (count == 0) return List.of();
        List<Call> batch = new ArrayList<>(count);
        for (int slot = 0; slot < slots.length() && size.get() > 0; slot++) {
            Call call = slots.get(slot);
            if (call != null && removeAt(slot, call)) batch.add(call);
        }
        return batch;
    }

    void failAll(int code) {
        for (Call call : drain()) call.fail(code);
    }
}
