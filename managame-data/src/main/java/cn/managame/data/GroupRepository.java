package cn.managame.data;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static cn.managame.data.DataOperation.DELETE;
import static cn.managame.data.DataOperation.INSERT;
import static cn.managame.data.DataOperation.UPDATE;

import cn.managame.data.internal.ChangeSet;
import cn.managame.data.internal.EntityKeys;
import cn.managame.data.internal.PendingChange;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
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
 * leaves memory, as does one {@link #evict}ed; loaded again, it has its unwritten entities, the very same instances.
 *
 * <p>A repository registered with {@code preloadedRepositories} reads its whole table while GameData is built and
 * keeps every group in memory for good: a group not in memory has no entities, so no read asks the database, and
 * {@link #all()} lists every group.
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
    /** Whether the whole table is in memory, so a group not in memory has no entities. */
    private boolean preloaded;

    protected GroupRepository() {}

    /** A preloaded repository's cache never expires. */
    final void bind(ChangeSet changes, EntityKeys keys, Duration cacheExpire, boolean preloaded) {
        entityType = changes.type();
        this.keys = keys;
        mapper = changes.mapper();
        this.changes = changes;
        this.preloaded = preloaded;
        Caffeine<Object, Object> cache = preloaded ? Caffeine.newBuilder() : Caffeine.newBuilder().expireAfterAccess(cacheExpire);
        groups = cache.recordStats().build(this::load);
    }

    /** Reads the whole table into memory; GameData calls it while building a preloaded repository. */
    final int preload() {
        List<Object> rows = loadTable();
        for (Object row : rows) {
            GroupKeys key = keys.groupKeyOf(row);
            ConcurrentHashMap<MK, E> group = groups.asMap().get(key);
            if (group == null) {
                group = new ConcurrentHashMap<>();
                groups.put(key, group);
            }
            addLoaded(key, group, row);
        }
        return rows.size();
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
     * has no such entity. {@code change} runs on this thread and must not change the entity's keys.
     */
    public final boolean update(GroupKeys groupKey, MK mapKey, Consumer<? super E> change) {
        Objects.requireNonNull(change, "change");
        E entity = get(groupKey, mapKey);
        if (entity == null) return false;
        change.accept(entity);
        // Memory gave the entity at these keys a moment ago: recorded under them, without making the keys from the
        // entity and looking it up again as update(entity) must.
        changes.add(UPDATE, keys.idOf(entity), groupKey, mapKey, entity);
        return true;
    }

    /** Adds an entity to its group; IllegalStateException when the group has one at its map key. */
    public final void insert(E entity) {
        Object id = keys().idOf(entity);
        GroupKeys groupKey = keys.groupKeyOf(entity);
        ConcurrentHashMap<MK, E> group = preloaded ? groups.asMap().computeIfAbsent(groupKey, key -> new ConcurrentHashMap<>()) : groups.get(groupKey);
        group.compute(mapKeyOf(entity), (key, existing) -> {
            if (existing != null) throw new IllegalStateException(entityName() + " " + key + " already exists in group " + groupKey);
            changes.add(INSERT, id, groupKey, key, entity);
            return entity;
        });
    }

    /**
     * Records that the entity changed, to be written with the state it has when the round writes it.
     * IllegalStateException when its group has no entity at its map key, or another one.
     */
    public final void update(E entity) {
        Object id = keys().idOf(entity);
        GroupKeys groupKey = keys.groupKeyOf(entity);
        MK mapKey = mapKeyOf(entity);
        ConcurrentHashMap<MK, E> group = group(groupKey);
        if (group == null) throw new IllegalStateException(entityName() + " " + mapKey + " does not exist in group " + groupKey);
        if (group.get(mapKey) == entity) {   // the usual case: the entity in memory changed
            changes.add(UPDATE, id, groupKey, mapKey, entity);
            return;
        }
        group.compute(mapKey, (key, existing) -> {
            if (existing == null) throw new IllegalStateException(entityName() + " " + key + " does not exist in group " + groupKey);
            if (!id.equals(keys.idOf(existing)))
                throw new IllegalStateException(entityName() + " " + key + " of group " + groupKey + " is " + keys.idOf(existing) + ", not " + id);
            changes.add(UPDATE, id, groupKey, key, entity);
            return entity;
        });
    }

    /** Deletes the entity only if its group and map key still hold the same id. */
    public final void delete(E entity) {
        GroupKeys groupKey = keys().groupKeyOf(entity);
        ConcurrentHashMap<MK, E> group = group(groupKey);
        if (group != null) delete(group, groupKey, mapKeyOf(entity), entity);
    }

    /** Deletes every entity of the group. */
    public final void deleteGroup(GroupKeys groupKey) {
        ConcurrentHashMap<MK, E> group = group(keys().checkGroupKey(groupKey));
        if (group == null) return;
        for (MK mapKey : new ArrayList<>(group.keySet())) delete(group, groupKey, mapKey, null);
    }

    /**
     * Drops the group from memory; its changes not yet written are written all the same. IllegalStateException for a
     * preloaded repository, where a group not in memory has no entities.
     */
    public final void evict(GroupKeys groupKey) {
        GroupKeys checked = keys().checkGroupKey(groupKey);
        if (preloaded) throw new IllegalStateException(getClass().getName() + " is preloaded and keeps every group in memory");
        groups.invalidate(checked);
    }

    /** Drops what expired now rather than at the next use; GameData calls it every flush interval. */
    final void cleanUp() { groups.cleanUp(); }

    final EntityStats stats() {
        return new EntityStats(entityType.entityClass(), groups.estimatedSize(), changes.waiting(), changes.written(),
                changes.failures(), changes.dropped(), groups.stats());
    }

    /** Reports what {@link #stats} reads to {@code metrics}; GameData closes the meters. */
    final List<Meter> report(Metrics metrics) { return DataMetrics.entity(metrics, entityType.entityClass(), groups, changes); }

    private void delete(ConcurrentHashMap<MK, E> group, GroupKeys groupKey, MK mapKey, E expected) {
        group.computeIfPresent(mapKey, (key, existing) -> {
            Object id = keys.idOf(existing);
            if (expected != null && expected != existing && !id.equals(keys.idOf(expected))) return existing;
            changes.add(DELETE, id, groupKey, key, existing);
            return null;
        });
    }

    /**
     * The group, from memory or loaded on this thread; null for a group a preloaded repository does not have, which is
     * kept nowhere. Changes are made only to a group in memory, after loading it, so a group evicted while one is made
     * gets the change from the change set when it is loaded again.
     */
    private ConcurrentHashMap<MK, E> group(GroupKeys groupKey) { return preloaded ? groups.getIfPresent(groupKey) : groups.get(groupKey); }

    /** What the database has for the group with its unwritten changes laid over; runs inside the cache. */
    private ConcurrentHashMap<MK, E> load(GroupKeys groupKey) {
        Map<Object, PendingChange> unwritten = changes.findGroup(groupKey);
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
    private ConcurrentHashMap<MK, E> groupOf(GroupKeys groupKey, List<Object> rows, Map<Object, PendingChange> unwritten) {
        ConcurrentHashMap<MK, E> group = new ConcurrentHashMap<>();
        for (Object entity : rows) {
            if (!unwritten.isEmpty() && unwritten.containsKey(keys.idOf(entity))) continue;
            addLoaded(groupKey, group, entity);
        }
        for (PendingChange change : unwritten.values()) if (change.operation() != DELETE) group.put((MK) change.mapKey(), (E) change.entity());
        return group;
    }

    @SuppressWarnings("unchecked")
    private void addLoaded(GroupKeys groupKey, ConcurrentHashMap<MK, E> group, Object row) {
        MK mapKey = mapKeyOf((E) row);
        if (group.putIfAbsent(mapKey, (E) row) != null)
            throw new DataException(DATA_LOAD_FAILED, "group " + groupKey + " of " + entityName() + " has two rows with map key " + mapKey, null);
    }

    private List<Object> loadTable() {
        try {
            return mapper.loadTable(entityType);
        } catch (Exception e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot load the table of " + entityName(), e);
        }
    }

    @SuppressWarnings("unchecked")
    private MK mapKeyOf(E entity) { return (MK) keys.mapKeyOf(entity); }

    private String entityName() { return entityType.entityClass().getSimpleName(); }

    private EntityKeys keys() {
        if (keys == null) throw new IllegalStateException(getClass().getName() + " was not built by GameData");
        return keys;
    }
}
