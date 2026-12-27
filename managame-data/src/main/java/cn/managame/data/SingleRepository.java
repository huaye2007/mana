package cn.managame.data;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static cn.managame.data.DataOperation.DELETE;
import static cn.managame.data.DataOperation.INSERT;
import static cn.managame.data.DataOperation.UPDATE;

import cn.managame.data.internal.ChangeSet;
import cn.managame.data.internal.EntityKeys;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Entities kept by their {@code @Id}, such as players. Extend it with the id and entity types and nothing else,
 * {@code class Players extends SingleRepository<Long, Player> {}}, and get the instance from
 * {@link GameData#repository}.
 *
 * <p>Reads come from memory; an entity not in memory is loaded on the asking thread, once however many threads ask for
 * it, and they block while the database answers (fine on a virtual thread, never on a Netty EventLoop). Changes go to
 * memory at once and to the database in the next round, which reads the entity then: after changing an entity, call
 * {@link #update(Object)} (or change it through {@link #update(Object, Consumer)}), and keep its collections
 * thread-safe. Every method may be called from any thread; changes to one entity are the application's to make one at
 * a time.
 *
 * <p>Memory knows which ids exist: {@code insert} of an id in memory throws, {@code update} of an id known not to
 * exist throws, and {@code delete} of one does nothing. Changes of ids not in memory never read the database. An
 * entity unused for the builder's {@code cacheExpire} leaves memory. A later {@code get}
 * returns its unwritten state if it has one, the very same instance.
 *
 * <p>A repository registered with {@code preloadedRepositories} reads its whole table while GameData is built and
 * keeps every entity in memory for good: an id not in memory does not exist, so no read asks the database, and
 * {@link #all()} lists every entity.
 *
 * @param <ID> the type of the {@code @Id} field, boxed for primitives
 * @param <E> the entity type
 */
public abstract class SingleRepository<ID, E> {
    /** Kept in memory, by a repository that loads on demand, in place of an entity the database does not have. */
    private static final Object NOT_FOUND = new Object();

    /** By id, the entity or NOT_FOUND. */
    private LoadingCache<Object, Object> entities;
    private EntityType entityType;
    private EntityKeys keys;
    private EntityMapper mapper;
    private ChangeSet changes;
    /** Replaced at the start of a load so updates without overlapping loads need no second cache lookup. */
    private volatile Object loadStamp;
    /** Whether the whole table is in memory, so an id not in memory does not exist. */
    private boolean preloaded;

    protected SingleRepository() {}

    /** A preloaded repository's cache never expires. */
    final void bind(ChangeSet changes, Duration cacheExpire, boolean preloaded) {
        entityType = changes.type();
        keys = changes.keys();
        mapper = changes.mapper();
        this.changes = changes;
        this.preloaded = preloaded;
        Caffeine<Object, Object> cache = preloaded ? Caffeine.newBuilder() : Caffeine.newBuilder().expireAfterAccess(cacheExpire);
        entities = cache.recordStats().build(this::load);
    }

    final void preload(List<Object> rows) {
        for (Object row : rows) {
            Object id = keys.loadedId(row);
            if (entities.asMap().putIfAbsent(id, row) != null)
                throw new DataException(DATA_LOAD_FAILED, entityName() + " has two rows with @Id " + id, null);
        }
    }

    /** The entity, from memory or loaded while this thread waits; null when the database has none. */
    public final E get(ID id) {
        Object key = keys().checkId(id);
        return entityOf(preloaded ? entities.getIfPresent(key) : entities.get(key));
    }

    /**
     * Every entity, live and for reading, of a repository registered with {@code preloadedRepositories};
     * IllegalStateException for one that loads on demand, whose memory holds only some.
     */
    @SuppressWarnings("unchecked")
    public final Collection<E> all() {
        keys();
        if (!preloaded) throw new IllegalStateException(getClass().getName() + " loads on demand, so memory holds only some of its entities");
        return (Collection<E>) (Collection<?>) entities.asMap().values();
    }

    /**
     * The entity, or one made by {@code factory} and inserted in the same step when the database has none. The factory
     * must return an entity with this {@code @Id}; when another thread inserts the id first, its entity is returned
     * instead.
     */
    public final E getOrCreate(ID id, Function<? super ID, ? extends E> factory) {
        Objects.requireNonNull(factory, "factory");
        E existing = get(id);
        if (existing != null) return existing;
        changes.checkOpen();
        changes.checkConflict(id);
        E created = Objects.requireNonNull(factory.apply(id), "factory returned null");
        if (!keys.hasId(created, id))
            throw new IllegalArgumentException("factory made " + entityName() + " " + keys.idOf(created) + " for " + id);
        return entityOf(entities.asMap().compute(id, (key, current) -> {
            // The cached miss may have expired while the factory ran, along with another caller's insert.
            if (current == null && !preloaded) current = load(key);
            if (current != null && current != NOT_FOUND) return current;
            changes.add(INSERT, key, null, null, created);
            return created;
        }));
    }

    /**
     * Changes the entity and records the update in one call, so the two cannot come apart; false, changing nothing,
     * when the database has no such entity. {@code change} runs on this thread outside the cache lock and must not
     * change the id. If a concurrent read reloads the row meanwhile, the updated instance replaces the reloaded one.
     */
    public final boolean update(ID id, Consumer<? super E> change) {
        Objects.requireNonNull(change, "change");
        writableKeys();
        Object stamp = loadStamp;
        E entity = get(id);
        if (entity == null) return false;
        changes.checkConflict(id);
        boolean changedId;
        try { change.accept(entity); }
        finally { changedId = keys.restoreId(entity, id); }
        if (changedId) throw new IllegalArgumentException(entityName() + " update changed @Id " + id);
        recordUpdate(id, entity, stamp);
        return true;
    }

    /** Adds a new entity; IllegalStateException when one with its id is in memory. */
    public final void insert(E entity) {
        Object id = writableKeys().idOf(entity);
        entities.asMap().compute(id, (key, current) -> {
            if (current != null && current != NOT_FOUND) throw new IllegalStateException(entityName() + " " + key + " already exists");
            changes.add(INSERT, key, null, null, entity);
            return entity;
        });
    }

    /**
     * Records that the entity changed, to be written with the state it has when the round writes it. The entity
     * becomes the one in memory for its id. IllegalStateException when the id is known not to exist.
     */
    public final void update(E entity) {
        Object id = writableKeys().idOf(entity);
        Object stamp = loadStamp;
        if (entities.asMap().get(id) == entity) {   // the usual case: the entity in memory changed
            recordUpdate(id, entity, stamp);
            return;
        }
        entities.asMap().compute(id, (key, current) -> {
            if (current == NOT_FOUND || current == null && preloaded) throw new IllegalStateException(entityName() + " " + key + " does not exist");
            changes.add(UPDATE, key, null, null, entity);
            return entity;
        });
    }

    private void recordUpdate(Object id, E entity, Object stamp) {
        changes.add(UPDATE, id, null, null, entity);
        // A reload started before add may still be publishing an older instance. A put waits for it.
        if (stamp != loadStamp && entities.policy().getIfPresentQuietly(id) != entity) entities.put(id, entity);
    }

    /** Deletes the entity with this id, whether or not it is in memory; nothing when it is known not to exist. */
    public final void delete(ID id) {
        entities.asMap().compute(writableKeys().checkId(id), (key, current) -> {
            if (current == NOT_FOUND || current == null && preloaded) return current;
            changes.add(DELETE, key, null, null, current);
            return preloaded ? null : NOT_FOUND;
        });
    }

    /** Drops expired entries. GameData calls it every flush interval. */
    final void cleanUp() { entities.cleanUp(); }

    final EntityStats stats() {
        return new EntityStats(entityType.entityClass(), entities.estimatedSize(), changes.waiting(), changes.written(),
                changes.failures(), changes.dropped(), entities.stats());
    }

    /** Reports what {@link #stats} reads to {@code metrics}; GameData closes the meters. */
    final List<Meter> report(Metrics metrics) { return DataMetrics.entity(metrics, entityType.entityClass(), entities, changes); }

    /**
     * The entity's newest state: its change not yet written, or else what the database has. Runs inside the cache, so
     * a change of the id made by another thread meanwhile waits for the load and then applies to its result.
     */
    private Object load(Object id) {
        loadStamp = new Object();
        Object pending = changes.find(id, NOT_FOUND);
        if (pending != null) return pending;
        Object loaded;
        try {
            loaded = mapper.load(entityType, id);
            if (loaded != null && !keys.hasId(loaded, id))
                throw new IllegalArgumentException("wrong @Id returned for " + entityName() + " " + id);
        } catch (Exception e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot load " + entityName() + " " + id, e);
        }
        return loaded == null ? NOT_FOUND : loaded;
    }

    @SuppressWarnings("unchecked")
    private E entityOf(Object entity) { return entity == NOT_FOUND ? null : (E) entity; }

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
