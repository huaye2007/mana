package cn.managame.data.internal;

import static cn.managame.data.DataOperation.DELETE;
import static cn.managame.data.DataOperation.DELETE_INSERT;
import static cn.managame.data.DataOperation.INSERT;
import static cn.managame.data.DataOperation.UPDATE;

import cn.managame.data.DataOperation;
import cn.managame.data.GroupKeys;
import cn.managame.data.spi.Change;
import cn.managame.data.spi.EntityField;
import cn.managame.data.spi.EntityType;

/**
 * A row's change waiting in its {@link ChangeSet}, the only one of its row. Its operation, map key and entity change
 * only while it waits, under the change set's lock, never while a round writes it: a row changed meanwhile gets another
 * change in its place. Not API: it may change in any release.
 */
final class PendingChange implements Change, ChangeSet.Rows {
    final Object id;
    final GroupKeys group;
    Object slot;
    DataOperation operation;
    Object entity;
    /** Whether the round in progress took it; set and cleared under the change set's lock. */
    private boolean writing;
    /** Set by the thread writing it once it is written or given up, so that the round's end removes it. */
    private boolean finished;
    /** A rejected insert, distinct from an insert whose commit could not be confirmed. */
    private boolean rejected;
    /** An insert or replacement in progress when this change arrived. Cleared at the end of that round. */
    private PendingChange priorInsert;

    PendingChange(DataOperation operation, Object id, GroupKeys group, Object slot, Object entity) {
        this.operation = operation;
        this.id = id;
        this.group = group;
        this.slot = slot;
        this.entity = entity;
    }

    /** Merge under the segment lock. Null cancels a pending insert. A row being written stays untouched. */
    PendingChange merge(DataOperation next, Object slot, Object entity) {
        if (writing) {
            boolean inserting = operation == INSERT || operation == DELETE_INSERT;
            DataOperation after = merge(inserting ? UPDATE : operation, next);
            if (after == DELETE && operation == DELETE) return this;
            var successor = new PendingChange(after, id, group, slot, entity != null ? entity : this.entity);
            if (inserting) successor.priorInsert = this;
            return successor;
        }
        DataOperation merged = merge(operation, next);
        if (merged == null) return null;
        operation = merged;
        this.slot = slot;
        if (entity != null) this.entity = entity;
        return this;
    }

    void beginWrite() { writing = true; }

    void written() { finished = true; }

    void failed(boolean rejected) {
        finished = true;
        this.rejected = rejected;
    }

    /** Resolve a concurrent change against the previous insert's result. Return true to remove this row. */
    boolean endRound() {
        if (priorInsert != null) {
            if (priorInsert.rejected && priorInsert.operation == INSERT) {
                if (operation == DELETE) return true;
                operation = INSERT;
            } else if (priorInsert.rejected && operation == UPDATE) {
                // A rejected replacement left the old row and its original keys in storage.
                operation = DELETE_INSERT;
            }
            priorInsert = null;
        }
        writing = false;
        return finished;
    }

    /**
     * What a row with a {@code waiting} change that gets a {@code next} one is written as: the merged operation, or
     * null when nothing is left to write (a row inserted and deleted before either was written).
     */
    private static DataOperation merge(DataOperation waiting, DataOperation next) {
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

    @Override public Object id() { return id; }

    @Override public Object entity() { return entity; }

    @Override public Object value(EntityType type, EntityField field) {
        if (field == type.id()) return id;
        if (group != null) {
            int index = type.groupKeys().indexOf(field);
            if (index >= 0) return group.valueAt(index);
            index = type.mapKeys().indexOf(field);
            if (index >= 0) return slot instanceof Object[] parts ? parts[index] : slot;
        }
        return field.get(entity);
    }

    /** Never identify a failed write by a callback's temporarily changed id. */
    Object entityOrId(EntityKeys keys) { return entity != null && keys.hasId(entity, id) ? entity : id; }
}
