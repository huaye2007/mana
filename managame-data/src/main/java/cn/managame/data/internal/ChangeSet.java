package cn.managame.data.internal;

import static cn.managame.data.DataOperation.DELETE;
import static cn.managame.data.DataOperation.DELETE_INSERT;
import static cn.managame.data.DataOperation.INSERT;
import static cn.managame.data.DataOperation.UPDATE;

import cn.managame.data.DataOperation;
import cn.managame.data.GroupKeys;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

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
    /** What the rounds did since GameData was built, counted by the write thread; read by stats. */
    final AtomicLong written = new AtomicLong(), failures = new AtomicLong(), dropped = new AtomicLong();
    private volatile boolean closed;
    /** Advanced before the writer visits the first segment of a grouped type. */
    private volatile long groupRound;

    /**
     * The changes of the rows of one segment. Padded to a cache line of its own, so threads locking neighbouring
     * segments do not slow each other down.
     */
    @SuppressWarnings("unused")
    private static final class Segment {
        /** An ungrouped type's changes by id. */
        final HashMap<Object, PendingChange> byId;
        /** A grouped type's changes by group, each group's by id. */
        final HashMap<GroupKeys, HashMap<Object, PendingChange>> byGroup;
        /** How many changes the segment holds, those a round is writing included. */
        int size;
        long capturedRound;
        Map<GroupKeys, List<PendingChange>> captured;
        long p1, p2, p3, p4, p5, p6, p7;

        Segment(boolean grouped) {
            byId = grouped ? null : new HashMap<>();
            byGroup = grouped ? new HashMap<>() : null;
        }

        void takeGroups(long round, List<PendingChange> taken) {
            if (captured == null) {
                if (size != 0) for (var changes : byGroup.values()) take(changes, taken);
            } else {
                for (var rows : captured.values()) taken.addAll(rows);
                for (var entry : byGroup.entrySet())
                    if (!captured.containsKey(entry.getKey())) take(entry.getValue(), taken);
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

    /**
     * Adds a change of a row, into the one waiting when there is one. Throws IllegalStateException, changing nothing,
     * when the change cannot follow the waiting one (an insert of a row waiting to be inserted or updated, an update of
     * a row waiting to be deleted) or the change set is closed.
     *
     * @param mapKey the row's map key within {@code group} as its entity has it now; null for an ungrouped type
     * @param entity the entity to write; null only for a delete of a row not in memory
     */
    public void add(DataOperation operation, Object id, GroupKeys group, Object mapKey, Object entity) {
        Segment segment = segmentOf(grouped ? group : id);
        synchronized (segment) {
            if (closed) throw new IllegalStateException("GameData is closed");
            HashMap<Object, PendingChange> changes = grouped ? segment.byGroup.computeIfAbsent(group, key -> new HashMap<>()) : segment.byId;
            if (grouped && operation != UPDATE && segment.capturedRound != groupRound) {
                // Preserve the boundary for this group only. The writer takes the rest of the segment.
                if (segment.captured == null) segment.captured = new HashMap<>();
                if (!segment.captured.containsKey(group)) {
                    List<PendingChange> rows = new ArrayList<>(changes.size());
                    take(changes, rows);
                    segment.captured.put(group, rows);
                }
            }
            PendingChange waiting = changes.get(id);
            if (waiting == null) {
                changes.put(id, new PendingChange(operation, id, mapKey, entity));
                segment.size++;
                return;
            }
            if (waiting.writing) {
                // A successful insert or replacement leaves a row. Only a new delete/insert can replace it again.
                boolean inserting = waiting.operation == INSERT || waiting.operation == DELETE_INSERT;
                DataOperation next = merge(inserting ? UPDATE : waiting.operation, operation);
                if (next == DELETE && waiting.operation == DELETE) return;
                PendingChange successor = new PendingChange(next, id, mapKey, entity != null ? entity : waiting.entity);
                if (inserting) successor.priorInsert = waiting;
                changes.put(id, successor);
                return;
            }
            DataOperation next = merge(waiting.operation, operation);
            if (next == null) {
                changes.remove(id);
                segment.size--;
                if (grouped && changes.isEmpty()) segment.byGroup.remove(group);
                return;
            }
            waiting.operation = next;
            waiting.mapKey = mapKey;
            if (entity != null) waiting.entity = entity;
        }
    }

    /** A copy of the change of an ungrouped row, waiting or being written, or null when it has none. */
    public PendingChange find(Object id) {
        Segment segment = segmentOf(id);
        synchronized (segment) {
            PendingChange change = segment.byId.get(id);
            return change == null ? null : change.copy();
        }
    }

    /** Copies of the changes of a group's rows, waiting or being written, by id; empty when it has none. */
    public Map<Object, PendingChange> findGroup(GroupKeys group) {
        Segment segment = segmentOf(group);
        synchronized (segment) {
            HashMap<Object, PendingChange> changes = segment.byGroup.get(group);
            if (changes == null) return Map.of();
            Map<Object, PendingChange> copies = new HashMap<>();
            for (PendingChange change : changes.values()) copies.put(change.id, change.copy());
            return copies;
        }
    }

    boolean isEmpty() {
        for (Segment segment : segments) synchronized (segment) { if (segment.size > 0) return false; }
        return true;
    }

    /**
     * Starts a round: every change waiting, which stays here while it is written. The caller sets
     * {@link PendingChange#finished} on those it wrote or gave up, then calls {@link #endRound} before taking again.
     */
    List<PendingChange> takeAll() {
        List<PendingChange> taken = new ArrayList<>();
        long round = grouped ? ++groupRound : 0;
        for (Segment segment : segments) {
            synchronized (segment) {
                if (!grouped) {
                    if (segment.size > 0) take(segment.byId, taken);
                } else segment.takeGroups(round, taken);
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
                for (Iterator<HashMap<Object, PendingChange>> groups = segment.byGroup.values().iterator(); groups.hasNext(); ) {
                    HashMap<Object, PendingChange> changes = groups.next();
                    segment.size -= endRound(changes);
                    if (changes.isEmpty()) groups.remove();
                }
            }
        }
    }

    /** Refuses every later change; what is waiting stays to be written. */
    void close() { closed = true; }

    /**
     * What a row with a {@code waiting} change that gets a {@code next} one is written as: the merged operation, or
     * null when nothing is left to write (a row inserted and deleted before either was written).
     */
    static DataOperation merge(DataOperation waiting, DataOperation next) {
        return switch (waiting) {
            case INSERT -> switch (next) {
                case UPDATE -> INSERT;
                case DELETE -> null;
                default -> throw invalidSequence(waiting, next);
            };
            case UPDATE -> switch (next) {
                case UPDATE, DELETE -> next;
                default -> throw invalidSequence(waiting, next);
            };
            case DELETE -> switch (next) {
                case INSERT -> DELETE_INSERT;
                case DELETE -> DELETE;
                default -> throw invalidSequence(waiting, next);
            };
            case DELETE_INSERT -> switch (next) {
                case UPDATE -> DELETE_INSERT;
                case DELETE -> DELETE;
                default -> throw invalidSequence(waiting, next);
            };
            case LOG_INSERT -> throw invalidSequence(waiting, next);
        };
    }

    private static IllegalStateException invalidSequence(DataOperation waiting, DataOperation next) {
        return new IllegalStateException("cannot " + next + " a row waiting to " + waiting);
    }

    private static void take(HashMap<Object, PendingChange> changes, List<PendingChange> taken) {
        for (PendingChange change : changes.values()) {
            change.writing = true;
            taken.add(change);
        }
    }

    /** Ends the round for these changes; returns how many left. */
    private static int endRound(HashMap<Object, PendingChange> changes) {
        int removed = 0;
        for (Iterator<PendingChange> taken = changes.values().iterator(); taken.hasNext(); ) {
            PendingChange change = taken.next();
            if (change.priorInsert != null) {
                if (change.priorInsert.rejected && change.priorInsert.operation == INSERT) {
                    if (change.operation == DELETE) change.finished = true;
                    else change.operation = INSERT;
                } else if (change.priorInsert.rejected && change.operation == UPDATE) {
                    // A rejected replacement left the old row and its old keys in storage.
                    change.operation = DELETE_INSERT;
                }
                change.priorInsert = null;
            }
            if (change.finished) {
                taken.remove();
                removed++;
            } else change.writing = false;
        }
        return removed;
    }

    private Segment segmentOf(Object key) {
        int hash = key.hashCode();
        return segments[(hash ^ (hash >>> 16)) & (SEGMENTS - 1)];
    }
}
