package cn.managame.data.spi;

import cn.managame.data.DataOperation;
import cn.managame.data.GameData;
import cn.managame.data.GroupKeys;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Loads and writes entities in one database: {@code cn.managame.data.mysql.MysqlEntityMapper},
 * {@code cn.managame.data.mongo.MongoEntityMapper}, or the application's own. One instance serves every entity type
 * registered with it through {@link GameData.Builder#repositories(EntityMapper, java.util.Collection)}.
 *
 * <p>Loads run on whichever threads read repositories; writes run on the write threads, several entity types at once
 * but one type by one thread at a time, and read the entities at that moment.
 */
public interface EntityMapper {
    /**
     * Prepares to load and write entities of {@code type}, once per type while GameData is built, and throws when they
     * cannot be kept here, such as for a missing table or column.
     */
    void prepare(EntityType type);

    /** The entity with this id, or null when there is none. */
    Object load(EntityType type, Object id) throws Exception;

    /**
     * The entities with these ids that exist, in any order. By default {@link #load} of each id; a mapper that can read
     * them in one query overrides it.
     */
    default List<Object> loadAll(EntityType type, Collection<?> ids) throws Exception {
        List<Object> loaded = new ArrayList<>(ids.size());
        for (Object id : ids) {
            Object entity = load(type, id);
            if (entity != null) loaded.add(entity);
        }
        return loaded;
    }

    /**
     * Every entity of the type, read once while GameData is built for a repository registered with
     * {@code preloadedRepositories}. By default UnsupportedOperationException, which fails the build.
     */
    default List<Object> loadTable(EntityType type) throws Exception {
        throw new UnsupportedOperationException(getClass().getName() + " cannot load a whole table");
    }

    /** Every entity whose {@code @GroupKey} fields equal the key's values, in order. */
    List<Object> loadGroup(EntityType type, GroupKeys key) throws Exception;

    /**
     * Writes one batch of changes with the same operation. An UPDATE of a missing row may recreate it or fail.
     * Use a transaction or idempotent writes. Throw {@link UnknownWriteResultException} if an unconfirmed write
     * cannot safely be replayed.
     */
    void write(EntityType type, DataOperation operation, List<? extends Change> batch) throws Exception;

    /**
     * Whether to retry the same batch and operation once immediately. The default recognizes JDBC, network and
     * timeout failures and concurrent modification. Rejected batches are tried one row at a time, keeping a
     * group's replacements together. Final failures go to the DataErrorHandler.
     */
    default boolean isRetryable(Throwable failure) { return RetryableFailures.isRetryable(failure); }
}
