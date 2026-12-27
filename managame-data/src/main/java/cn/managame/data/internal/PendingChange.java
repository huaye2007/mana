package cn.managame.data.internal;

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
final class PendingChange implements Change {
    final Object id;
    final GroupKeys group;
    Object slot;
    DataOperation operation;
    Object entity;
    /** Whether the round in progress took it; set and cleared under the change set's lock. */
    boolean writing;
    /** Set by the thread writing it once it is written or given up, so that the round's end removes it. */
    boolean finished;
    /** A rejected insert, distinct from an insert whose commit could not be confirmed. */
    boolean rejected;
    /** An insert or replacement in progress when this change arrived. Cleared at the end of that round. */
    PendingChange priorInsert;

    PendingChange(DataOperation operation, Object id, GroupKeys group, Object slot, Object entity) {
        this.operation = operation;
        this.id = id;
        this.group = group;
        this.slot = slot;
        this.entity = entity;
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
