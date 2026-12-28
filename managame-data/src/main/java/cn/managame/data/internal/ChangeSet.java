package cn.managame.data.internal;

import static cn.managame.data.DataOperation.DELETE;
import static cn.managame.data.DataOperation.UPDATE;

import cn.managame.data.DataOperation;
import cn.managame.data.GroupKeys;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * One entity type's changes not yet written, one per row, and the mapper that writes them. A new change of a row goes
 * into the one waiting, so a row changed many times between rounds is written once, with the state it has then. A
 * round takes every change ({@link #takeAll}), marks those it wrote or gave up, and ends ({@link #endRound}), which
 * removes them and leaves the others to the next round. A change stays here until then, visible to {@link #find} and
 * {@link #findGroup}, so a load never reads a row older than its last change.
 *
 * <p>A change is not touched while a round writes it. A row changed meanwhile gets another change in its place, one
 * that depends on the outcome of an insert in progress. A rejected insert never authorizes a later change
 * to replace or delete an existing row.
 *
 * <p>Rows are spread over segments by id, or by group for a grouped type, each with its own lock, so business threads
 * adding changes rarely wait for each other. Grouped inserts and deletes share a round boundary across segments:
 * a transfer must never write the insert at its destination before the delete at its source.
 *
 * <p>Not API: it may change in any release.
 */
public final class ChangeSet {
    private static final int SEGMENTS = 64;
    final EntityKeys keys;
    final EntityMapper mapper;
    private final boolean grouped;
    private final Segment[] segments = new Segment[SEGMENTS];
    /** An insert rejected for an existing id must not turn into an update or delete of that row. */
    private volatile Set<Object> conflicts;
    /** What the rounds did since GameData was built, counted by the write thread; read by stats. */
    final AtomicLong written = new AtomicLong(), failures = new AtomicLong(), dropped = new AtomicLong();
    private volatile boolean closed;
    /** Advanced before the writer visits the first segment of a grouped type. */
    private volatile long groupRound;

    /** A group stores its first pending row directly. A second id needs a map. */
    sealed interface Rows permits PendingChange, ById {}

    private static final class ById extends HashMap<Object, PendingChange> implements Rows {
        ById(int capacity) { super(capacity); }
    }

    /**
     * The changes of the rows of one segment. Padded to a cache line of its own, so threads locking neighbouring
     * segments do not slow each other down.
     */
    @SuppressWarnings("unused")
    private static final class Segment {
        /** An ungrouped type's changes by id. */
        final ById byId;
        final HashMap<GroupKeys, Rows> byGroup;
        /** How many changes the segment holds, those a round is writing included. */
        int size;
        long capturedRound;
        Map<GroupKeys, List<PendingChange>> captured;
        long p1, p2, p3, p4, p5, p6, p7;

        Segment(boolean grouped) {
            byId = grouped ? null : new ById(16);
            byGroup = grouped ? new HashMap<>() : null;
        }

        /** Keep the old rows of just this group for the writer, even if the group was empty. */
        void capture(GroupKeys group, Rows rows) {
            if (captured == null) captured = new HashMap<>();
            if (captured.containsKey(group)) return;
            if (rows == null) {
                captured.put(group, List.of());
            } else if (rows instanceof PendingChange row) {
                row.beginWrite();
                captured.put(group, List.of(row));
            } else {
                var batch = new ArrayList<PendingChange>(((ById) rows).size());
                take(rows, batch::add);
                captured.put(group, batch);
            }
        }

        void takeGroups(long round, Consumer<PendingChange> takeRow) {
            if (captured == null) {
                if (size != 0) for (var changes : byGroup.values()) take(changes, takeRow);
            } else {
                for (var rows : captured.values()) rows.forEach(takeRow);
                for (var entry : byGroup.entrySet())
                    if (!captured.containsKey(entry.getKey())) take(entry.getValue(), takeRow);
                captured = null;
            }
            capturedRound = round;
        }
    }

    public ChangeSet(EntityKeys keys, EntityMapper mapper) {
        this.keys = keys;
        this.mapper = mapper;
        grouped = !keys.type.groupKeys().isEmpty();
        for (int i = 0; i < SEGMENTS; i++) segments[i] = new Segment(grouped);
    }

    public EntityType type() { return keys.type; }

    public EntityKeys keys() { return keys; }

    public EntityMapper mapper() { return mapper; }

    /** Changes waiting to be written, those the round in progress took included. */
    public int waiting() {
        int waiting = 0;
        for (Segment segment : segments) synchronized (segment) { waiting += segment.size; }
        return waiting;
    }

    /** Changes written since GameData was built. */
    public long written() { return written.get(); }

    /** Writes that failed since GameData was built, a batch or a single change each counting once. */
    public long failures() { return failures.get(); }

    /** Changes handed to the DataErrorHandler since GameData was built. */
    public long dropped() { return dropped.get(); }

    public void checkOpen() {
        if (closed) throw new IllegalStateException("GameData is closed");
    }

    /** Only the writer for this type records conflicts. */
    void blockWrites(Object id) {
        if (conflicts == null) conflicts = ConcurrentHashMap.newKeySet();
        conflicts.add(id);
    }

    public void checkConflict(Object id) {
        if (conflicts != null && conflicts.contains(id)) throw new IllegalStateException(type() + " cannot write @Id " + id + " after an insert conflict");
    }

    public void checkGroupDelete(Iterable<?> rows) {
        if (conflicts != null) for (Object row : rows) checkConflict(keys.idOf(row));
    }

    /**
     * Adds a change of a row, into the one waiting when there is one. Throws IllegalStateException, changing nothing,
     * when the change cannot follow the waiting one (an insert of a row waiting to be inserted or updated, an update of
     * a row waiting to be deleted) or the change set is closed.
     *
     * @param slot the row's map key or its typed components, null for deletes and ungrouped rows
     * @param entity the entity to write; null only for a delete of a row not in memory
     */
    public void add(DataOperation operation, Object id, GroupKeys group, Object slot, Object entity) {
        Segment segment = segmentOf(grouped ? group : id);
        synchronized (segment) {
            checkOpen();
            checkConflict(id);
            Rows rows = grouped ? segment.byGroup.get(group) : segment.byId;
            if (grouped && operation != UPDATE && segment.capturedRound != groupRound)
                segment.capture(group, rows);
            if (rows == null) {
                segment.byGroup.put(group, new PendingChange(operation, id, group, slot, entity));
                segment.size++;
                return;
            }
            if (rows instanceof PendingChange first) {
                if (first.id.equals(id)) {
                    PendingChange merged = first.merge(operation, slot, entity);
                    if (merged == null) {
                        segment.byGroup.remove(group);
                        segment.size--;
                    } else if (merged != first) segment.byGroup.put(group, merged);
                    return;
                }
                var byId = new ById(4);
                byId.put(first.id, first);
                segment.byGroup.put(group, byId);
                rows = byId;
            }
            ById byId = (ById) rows;
            PendingChange waiting = byId.get(id);
            if (waiting == null) {
                byId.put(id, new PendingChange(operation, id, group, slot, entity));
                segment.size++;
                return;
            }
            PendingChange merged = waiting.merge(operation, slot, entity);
            if (merged == null) {
                byId.remove(id);
                segment.size--;
                if (grouped && byId.isEmpty()) segment.byGroup.remove(group);
            } else if (merged != waiting) byId.put(id, merged);
        }
    }

    /** The unwritten entity, the repository's marker for a deletion, or null when the id has no change. */
    public Object find(Object id, Object deleted) {
        Segment segment = segmentOf(id);
        synchronized (segment) {
            PendingChange change = segment.byId.get(id);
            if (change == null) return null;
            return change.operation == DELETE ? deleted : change.entity;
        }
    }

    /** A group reload only needs the recorded slot and the live entity. */
    public record GroupRow(Object slot, Object entity) {}

    /** Unwritten rows by id, with null for a deletion so the database row is skipped. */
    public Map<Object, GroupRow> findGroup(GroupKeys group) {
        Segment segment = segmentOf(group);
        synchronized (segment) {
            Rows rows = segment.byGroup.get(group);
            if (rows == null) return Map.of();
            if (rows instanceof PendingChange row) return Collections.singletonMap(row.id, snapshot(row));
            ById changes = (ById) rows;
            Map<Object, GroupRow> result = HashMap.newHashMap(changes.size());
            for (PendingChange change : changes.values()) result.put(change.id, snapshot(change));
            return result;
        }
    }

    private static GroupRow snapshot(PendingChange row) {
        return row.operation == DELETE ? null : new GroupRow(row.slot, row.entity);
    }

    boolean isEmpty() {
        for (Segment segment : segments) synchronized (segment) { if (segment.size > 0) return false; }
        return true;
    }

    /**
     * Starts a round: every change waiting, which stays here while it is written. Call {@link #endRound} before taking again.
     */
    Map<DataOperation, List<PendingChange>> takeAll() {
        var taken = new EnumMap<DataOperation, List<PendingChange>>(DataOperation.class);
        Consumer<PendingChange> takeRow = row -> taken.computeIfAbsent(row.operation, key -> new ArrayList<>()).add(row);
        long round = grouped ? ++groupRound : 0;
        for (Segment segment : segments) {
            synchronized (segment) {
                if (!grouped) {
                    if (segment.size > 0) take(segment.byId, takeRow);
                } else segment.takeGroups(round, takeRow);
            }
        }
        return taken;
    }

    /** Remove finished changes and resolve any changes made during an insert. */
    void endRound() {
        for (Segment segment : segments) {
            synchronized (segment) {
                if (segment.size == 0) continue;
                if (!grouped) {
                    segment.size -= endRound(segment.byId);
                    continue;
                }
                for (var groups = segment.byGroup.values().iterator(); groups.hasNext(); ) {
                    Rows rows = groups.next();
                    if (rows instanceof PendingChange row) {
                        if (!row.endRound()) continue;
                        segment.size--;
                    } else {
                        ById changes = (ById) rows;
                        segment.size -= endRound(changes);
                        if (!changes.isEmpty()) continue;
                    }
                    groups.remove();
                }
            }
        }
    }

    /** Refuses every later change; what is waiting stays to be written. */
    void close() { closed = true; }

    private static void take(Rows rows, Consumer<PendingChange> takeRow) {
        if (rows instanceof PendingChange row) {
            row.beginWrite();
            takeRow.accept(row);
        } else {
            for (PendingChange row : ((ById) rows).values()) {
                row.beginWrite();
                takeRow.accept(row);
            }
        }
    }

    private static int endRound(ById changes) {
        int before = changes.size();
        for (var it = changes.values().iterator(); it.hasNext(); )
            if (it.next().endRound()) it.remove();
        return before - changes.size();
    }

    private Segment segmentOf(Object key) {
        int hash = key.hashCode();
        return segments[(hash ^ (hash >>> 16)) & (SEGMENTS - 1)];
    }
}
