package cn.managame.data;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static cn.managame.data.DataOperation.DELETE;
import static cn.managame.data.DataOperation.INSERT;
import static cn.managame.data.DataOperation.UPDATE;

import cn.managame.data.internal.ChangeSet;
import cn.managame.data.internal.ChangeSet.GroupRow;
import cn.managame.data.internal.EntityKeys;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Entities kept in groups, such as the items of each player: a group is every entity with the same {@code @GroupKey}
 * values, loaded with one query and held as a map by {@code @MapKey}, unique within the group. Extend it with the map
 * key and entity types and nothing else, {@code class Items extends GroupRepository<Integer, Item> {}}, and get the
 * instance from {@link GameData#repository}.
 *
 * <p>A group is loaded whole on first use, by reads and changes alike, on the asking thread, once however many threads
 * ask for it, and they block while the database answers. Changes go to memory at once, checked against the group, and
 * to the database in the next round, which reads the entities then: after changing an entity call
 * {@link #update(Object)}, and keep its collections thread-safe. A group unused for the builder's {@code cacheExpire}
 * leaves memory. A later load recovers its unwritten entities as the same instances.
 *
 * <p>The application serializes changes to the same entity or the same slot (group key and map key), even when
 * replacing an entity with a different id. Order a group deletion with every change to that group. Reads may overlap.
 *
 * <p>A repository registered with {@code preloadedRepositories} reads its whole table while GameData is built and
 * keeps every nonempty group in memory. Removing its last entity releases the group. Reads never query the database
 * and {@link #all()} lists every nonempty group.
 *
 * @param <MK> the type of the {@code @MapKey} field, boxed for primitives, or {@link String} for several
 *             fields combined by {@link MapKeys#of}
 * @param <E> the entity type
 */
public abstract class GroupRepository<MK, E> {
    /** By group key, the group's entities by map key. */
    private LoadingCache<GroupKeys, ConcurrentHashMap<MK, E>> groups;
    private EntityType entityType;
    private EntityKeys keys;
    private EntityMapper mapper;
    private ChangeSet changes;
    /** Replaced before reading pending changes. An unchanged stamp rules out any intervening reload. */
    private volatile Object loadStamp;
    /** Whether the whole table is in memory, so a group not in memory has no entities. */
    private boolean preloaded;

    protected GroupRepository() {}

    /** A preloaded repository's cache never expires. */
    final void bind(ChangeSet changes, Duration cacheExpire, boolean preloaded) {
        entityType = changes.type();
        keys = changes.keys();
        mapper = changes.mapper();
        this.changes = changes;
        this.preloaded = preloaded;
        Caffeine<Object, Object> cache = preloaded ? Caffeine.newBuilder() : Caffeine.newBuilder().expireAfterAccess(cacheExpire);
        groups = cache.recordStats().build(this::load);
    }

    final void preload(List<Object> rows) {
        var ids = rows.size() > 1 ? HashSet.newHashSet(rows.size()) : null;
        for (Object row : rows) {
            loadedId(row, ids);
            GroupKeys key = keys.groupKeyOf(row);
            ConcurrentHashMap<MK, E> group = groups.asMap().get(key);
            if (group == null) {
                group = new ConcurrentHashMap<>();
                groups.put(key, group);
            }
            addLoaded(key, group, row);
        }
    }

    /** The group, live and for reading, loaded first when not in memory; empty when the database has none. */
    public final Map<MK, E> getGroup(GroupKeys groupKey) {
        ConcurrentHashMap<MK, E> group = group(keys().checkGroupKey(groupKey));
        return group == null ? Map.of() : group;
    }

    /** The entity at {@code mapKey} in the group, or null. */
    public final E get(GroupKeys groupKey, MK mapKey) {
        keys().checkKeyType(mapKey);
        ConcurrentHashMap<MK, E> group = group(keys.checkGroupKey(groupKey));
        return group == null ? null : group.get(mapKey);
    }

    /**
     * Every group with entities, each live and for reading, of a repository registered with
     * {@code preloadedRepositories}; which groups there are is read when called. IllegalStateException for one that
     * loads on demand, whose memory holds only some.
     */
    public final Map<GroupKeys, Map<MK, E>> all() {
        keys();
        if (!preloaded) throw new IllegalStateException(getClass().getName() + " loads on demand, so memory holds only some of its groups");
        Map<GroupKeys, Map<MK, E>> all = new HashMap<>();
        groups.asMap().forEach((groupKey, group) -> { if (!group.isEmpty()) all.put(groupKey, group); });
        return all;
    }

    /**
     * Changes the entity at {@code mapKey} and records the update in one call; false, changing nothing, when the group
     * has no such entity. {@code change} runs on this thread outside the cache lock and must not change the entity's
     * keys. Key changes are reverted and rejected, even when the callback throws. Other fields are not rolled back.
     * If a concurrent read reloads the group meanwhile, the updated instance replaces the reloaded one.
     */
    public final boolean update(GroupKeys groupKey, MK mapKey, Consumer<? super E> change) {
        Objects.requireNonNull(change, "change");
        writableKeys();
        Object stamp = loadStamp;
        E entity = get(groupKey, mapKey);
        if (entity == null) return false;
        Object id = keys.idOf(entity);
        changes.checkConflict(id);
        // A composite slot is a joined String. Only that case needs the original typed components.
        Object slot = entityType.mapKeys().size() == 1 ? mapKey : keys.slotOf(entity);
        boolean changed;
        try {
            change.accept(entity);
        } finally {
            changed = keys.restoreId(entity, id) | keys.restoreSlot(entity, groupKey, slot);
        }
        if (changed) throw new IllegalArgumentException(entityName() + " update changed a key of " + id);
        changes.add(UPDATE, id, groupKey, slot, entity);
        if (stamp != loadStamp) updateReloaded(groupKey, mapKey, id, entity);
        return true;
    }

    /** Adds an entity to its group; IllegalStateException when the group has one at its map key. */
    public final void insert(E entity) {
        Object id = writableKeys().idOf(entity);
        GroupKeys groupKey = keys.groupKeyOf(entity);
        if (preloaded) {
            // Creation and removal of an empty group must be ordered with each insertion into it.
            groups.asMap().compute(groupKey, (key, group) -> {
                if (group == null) group = new ConcurrentHashMap<>();
                insert(group, key, id, entity);
                return group;
            });
        } else insert(groups.get(groupKey), groupKey, id, entity);
    }

    private void insert(ConcurrentHashMap<MK, E> group, GroupKeys groupKey, Object id, E entity) {
        Object slot = keys.slotOf(entity);
        MK key = mapKey(slot);
        if (group.containsKey(key)) throw new IllegalStateException(entityName() + " " + key + " already exists in group " + groupKey);
        changes.add(INSERT, id, groupKey, slot, entity);
        group.put(key, entity);
        if (!preloaded && groups.policy().getIfPresentQuietly(groupKey) != group) updateReloaded(groupKey, key, id, entity);
    }

    /**
     * Records that the entity changed, to be written with the state it has when the round writes it.
     * IllegalStateException when its group has no entity at its map key, or another one.
     */
    public final void update(E entity) {
        Object id = writableKeys().idOf(entity);
        GroupKeys groupKey = keys.groupKeyOf(entity);
        Object slot = keys.slotOf(entity);
        MK mapKey = mapKey(slot);
        Object stamp = loadStamp;
        var group = group(groupKey);
        E current = group == null ? null : group.get(mapKey);
        if (current == null) throw new IllegalStateException(entityName() + " " + mapKey + " does not exist in group " + groupKey);
        if (current != entity && !keys.hasId(current, id))
            throw new IllegalStateException(entityName() + " " + mapKey + " of group " + groupKey + " is " + keys.idOf(current) + ", not " + id);
        changes.add(UPDATE, id, groupKey, slot, entity);
        if (current != entity) group.put(mapKey, entity);
        if (stamp != loadStamp) updateReloaded(groupKey, mapKey, id, entity);
    }

    /** Deletes the entity only if its group and map key still hold the same id. */
    public final void delete(E entity) {
        Object id = writableKeys().idOf(entity);
        GroupKeys key = keys.groupKeyOf(entity);
        var group = group(key);
        if (group == null) return;
        MK slot = mapKey(keys.slotOf(entity));
        E existing = group.get(slot);
        if (existing == null || existing != entity && !keys.hasId(existing, id)) return;
        changes.add(DELETE, id, key, null, existing);
        group.remove(slot);
        if (preloaded) {
            // An insertion into another slot can still race with removal of the empty group.
            if (group.isEmpty()) groups.asMap().computeIfPresent(key, (k, current) -> current.isEmpty() ? null : current);
        } else if (groups.policy().getIfPresentQuietly(key) != group) updateReloaded(key, slot, id, null);
    }

    /** Deletes every entity of the group. */
    public final void deleteGroup(GroupKeys groupKey) {
        var group = group(writableKeys().checkGroupKey(groupKey));
        if (group == null || group.isEmpty()) return;
        changes.checkGroupDelete(group.values());
        group.forEach((slot, row) -> changes.add(DELETE, keys.idOf(row), groupKey, null, row));
        group.clear();
        if (!preloaded && groups.policy().getIfPresentQuietly(groupKey) == group) return;
        // Join an overlapping load once. Readers may already hold the reloaded map.
        groups.asMap().compute(groupKey, (key, current) -> {
            if (current != null && current != group) current.clear();
            return preloaded ? null : current;
        });
    }

    /** Drops what expired now rather than at the next use; GameData calls it every flush interval. */
    final void cleanUp() { groups.cleanUp(); }

    final EntityStats stats() {
        return new EntityStats(entityType.entityClass(), groups.estimatedSize(), changes.waiting(), changes.written(),
                changes.failures(), changes.dropped(), groups.stats());
    }

    /** Reports what {@link #stats} reads to {@code metrics}; GameData closes the meters. */
    final List<Meter> report(Metrics metrics) { return DataMetrics.entity(metrics, entityType.entityClass(), groups, changes); }

    /** Join an overlapping load. A later load already sees this change. */
    private void updateReloaded(GroupKeys key, MK slot, Object id, E replacement) {
        var current = groups.policy().getIfPresentQuietly(key);
        if (current == null) current = groups.asMap().compute(key, (k, value) -> value);
        if (current != null && current.get(slot) != replacement)
            current.compute(slot, (k, row) -> row == null || keys.hasId(row, id) ? replacement : row);
    }

    /**
     * The group, from memory or loaded on this thread; null for a group a preloaded repository does not have, which is
     * kept nowhere. Changes are made only to a group in memory, after loading it, so a group that expires during a change
     * gets the change from the change set when it is loaded again.
     */
    private ConcurrentHashMap<MK, E> group(GroupKeys groupKey) { return preloaded ? groups.getIfPresent(groupKey) : groups.get(groupKey); }

    /** What the database has for the group with its unwritten changes laid over; runs inside the cache. */
    private ConcurrentHashMap<MK, E> load(GroupKeys groupKey) {
        loadStamp = new Object();
        Map<Object, GroupRow> unwritten = changes.findGroup(groupKey);
        List<Object> rows;
        try {
            rows = mapper.loadGroup(entityType, groupKey);
        } catch (Exception e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot load " + entityName() + " group " + groupKey, e);
        }
        return groupOf(groupKey, rows, unwritten);
    }

    /**
     * A group of these rows with the unwritten changes, by id, laid over: a row with a change is as its change has it,
     * deleted or at the entity's map key now, whatever the database returned for its id.
     */
    @SuppressWarnings("unchecked")
    private ConcurrentHashMap<MK, E> groupOf(GroupKeys groupKey, List<Object> rows, Map<Object, GroupRow> unwritten) {
        ConcurrentHashMap<MK, E> group = rows.isEmpty() ? new ConcurrentHashMap<>() : new ConcurrentHashMap<>(rows.size());
        var ids = rows.size() > 1 ? HashSet.newHashSet(rows.size()) : null;
        for (Object entity : rows) {
            Object id = loadedId(entity, ids);
            if (!keys.inGroup(entity, groupKey))
                throw new DataException(DATA_LOAD_FAILED, entityName() + " " + id + " does not belong to group " + groupKey, null);
            if (!unwritten.isEmpty() && unwritten.containsKey(id)) continue;
            addLoaded(groupKey, group, entity);
        }
        for (GroupRow row : unwritten.values()) if (row != null) group.put(mapKey(row.slot()), (E) row.entity());
        return group;
    }

    private Object loadedId(Object row, HashSet<Object> ids) {
        Object id = keys.loadedId(row);
        if (ids != null && !ids.add(id)) throw new DataException(DATA_LOAD_FAILED, entityName() + " has two rows with @Id " + id, null);
        return id;
    }

    @SuppressWarnings("unchecked")
    private void addLoaded(GroupKeys groupKey, ConcurrentHashMap<MK, E> group, Object row) {
        MK mapKey = mapKey(keys.slotOf(row));
        if (group.putIfAbsent(mapKey, (E) row) != null)
            throw new DataException(DATA_LOAD_FAILED, "group " + groupKey + " of " + entityName() + " has two rows with map key " + mapKey, null);
    }

    @SuppressWarnings("unchecked")
    private MK mapKey(Object slot) { return (MK) (slot instanceof Object[] parts ? MapKeys.of(parts) : slot); }

    private String entityName() { return entityType.entityClass().getSimpleName(); }

    private EntityKeys writableKeys() {
        EntityKeys bound = keys();
        changes.checkOpen();
        return bound;
    }

    private EntityKeys keys() {
        if (keys == null) throw new IllegalStateException(getClass().getName() + " was not built by GameData");
        return keys;
    }
}
