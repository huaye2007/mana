package cn.managame.data.internal;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;

import cn.managame.data.DataException;
import cn.managame.data.GroupKeys;
import cn.managame.data.spi.EntityField;
import cn.managame.data.spi.EntityType;
import java.util.Objects;

/**
 * An entity type's keys as its repository uses them: read from an entity, and checked when the application passes
 * them. Not API: it may change in any release.
 */
public final class EntityKeys {
    final EntityType type;
    private final Class<?> keyType;

    public EntityKeys(EntityType type) {
        this.type = type;
        keyType = !type.mapKeys().isEmpty() ? (type.mapKeys().size() == 1 ? EntityType.boxed(type.mapKeys().getFirst().type()) : String.class)
                : EntityType.boxed(type.id().type());
    }

    /** What a SingleRepository's ids or a GroupRepository's map keys are: the boxed key type or String. */
    public Class<?> keyType() { return keyType; }

    public Object idOf(Object entity) {
        return requireId(type.id(), type.id().get(Objects.requireNonNull(entity, "entity")));
    }

    public boolean hasId(Object entity, Object id) { return type.id().matchesKey(entity, id); }

    public Object checkId(Object id) { return requireId(type.id(), id); }

    /** Restore a changed id so the cached instance still belongs to its slot. */
    public boolean restoreId(Object entity, Object id) { return restore(type.id(), entity, id); }

    /** Check every component even when a previous one changed. Only composite slots need separate values. */
    public boolean restoreSlot(Object entity, GroupKeys group, Object slot) {
        boolean changed = false;
        for (int i = 0; i < group.size(); i++)
            changed |= restore(type.groupKeys().get(i), entity, group.valueAt(i));
        if (type.mapKeys().size() == 1) return changed | restore(type.mapKeys().getFirst(), entity, slot);
        Object[] parts = (Object[]) slot;
        for (int i = 0; i < parts.length; i++)
            changed |= restore(type.mapKeys().get(i), entity, parts[i]);
        return changed;
    }

    private static boolean restore(EntityField field, Object entity, Object value) {
        if (field.matchesKey(entity, value)) return false;
        field.set(entity, value);
        return true;
    }

    public static Object requireId(EntityField field, Object id) {
        if (id == null || id instanceof Number number && number.longValue() == 0 || id instanceof String text && text.isBlank())
            throw new IllegalArgumentException(field.field() + " @Id must not be null, zero or blank");
        if (id.getClass() != EntityType.boxed(field.type()))
            throw new IllegalArgumentException(field.field() + " @Id has the wrong type: " + id.getClass().getSimpleName());
        return id;
    }

    public Object loadedId(Object row) {
        try {
            return idOf(row);
        } catch (IllegalArgumentException e) {
            throw new DataException(DATA_LOAD_FAILED, "invalid @Id loaded for " + name(), e);
        }
    }

    public GroupKeys groupKeyOf(Object entity) {
        if (type.groupKeys().size() == 1)
            return GroupKeys.of(Objects.requireNonNull(type.groupKeys().getFirst().get(entity), "@GroupKey"));
        Object[] values = new Object[type.groupKeys().size()];
        for (int i = 0; i < values.length; i++) values[i] = Objects.requireNonNull(type.groupKeys().get(i).get(entity), "@GroupKey");
        return GroupKeys.of(values);
    }

    /** Keep composite keys typed for storage. Only the repository's map uses the joined string. */
    public Object slotOf(Object entity) {
        if (type.mapKeys().size() == 1) return Objects.requireNonNull(type.mapKeys().getFirst().get(entity), "@MapKey");
        Object[] values = new Object[type.mapKeys().size()];
        for (int i = 0; i < values.length; i++) values[i] = type.mapKeys().get(i).get(entity);
        return values;
    }

    public GroupKeys checkGroupKey(GroupKeys key) { return requireGroupKey(type, key); }

    /** Check caller-supplied values before a backend uses them as a query filter. */
    public static GroupKeys requireGroupKey(EntityType type, GroupKeys key) {
        Objects.requireNonNull(key, "group key");
        if (key.size() != type.groupKeys().size())
            throw new IllegalArgumentException(type + " groups have " + type.groupKeys().size() + " key values, not " + key.size());
        for (int i = 0; i < key.size(); i++) {
            Class<?> expected = EntityType.boxed(type.groupKeys().get(i).type());
            if (key.valueAt(i).getClass() != expected)
                throw new IllegalArgumentException("group key value " + i + " of " + type + " must be " + expected.getSimpleName()
                        + ", not " + key.valueAt(i).getClass().getSimpleName());
        }
        return key;
    }

    /** Check a loaded row without allocating a GroupKeys for each row. */
    public boolean inGroup(Object row, GroupKeys group) {
        for (int i = 0; i < group.size(); i++)
            if (!type.groupKeys().get(i).matchesKey(row, group.valueAt(i))) return false;
        return true;
    }

    /** Throws IllegalArgumentException unless {@code key} is a map key of this entity's type. */
    public Object checkKeyType(Object key) {
        if (Objects.requireNonNull(key, "key").getClass() != keyType)
            throw new IllegalArgumentException(name() + " keys are " + keyType.getSimpleName() + ", not " + key.getClass().getSimpleName());
        return key;
    }

    private String name() { return type.entityClass().getSimpleName(); }
}
