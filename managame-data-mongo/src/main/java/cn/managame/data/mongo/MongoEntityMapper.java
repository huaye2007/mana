package cn.managame.data.mongo;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;

import cn.managame.data.DataException;
import cn.managame.data.DataOperation;
import cn.managame.data.GroupKeys;
import cn.managame.data.internal.EntityKeys;
import cn.managame.data.mongo.annotation.Collection;
import cn.managame.data.mongo.annotation.Field;
import cn.managame.data.spi.Change;
import cn.managame.data.spi.EntityField;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import cn.managame.data.spi.InsertFailureException;
import cn.managame.data.spi.InsertFailureException.IdCheck;
import cn.managame.data.spi.RetryableFailures;
import com.mongodb.ErrorCategory;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoConnectionPoolClearedException;
import com.mongodb.MongoException;
import com.mongodb.MongoExecutionTimeoutException;
import com.mongodb.MongoNodeIsRecoveringException;
import com.mongodb.MongoNotPrimaryException;
import com.mongodb.MongoServerUnavailableException;
import com.mongodb.MongoSocketException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.MongoWriteConcernException;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ReplaceOneModel;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.WriteModel;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.bson.BsonArray;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonValue;
import org.bson.codecs.configuration.CodecRegistry;

/**
 * Keeps entities in one MongoDB database, each entity type in its {@link Collection}, its {@code @Id} as {@code _id}
 * and every other saved field named after the field in snake case or by {@link Field}. Collections and maps are saved
 * as arrays and documents; other classes through the database's codec registry, where the application registers its
 * own. A missing ordinary field keeps its constructor value. Each id, group key and map key must be present and non-null.
 *
 * <p>The database must acknowledge writes. An unacknowledged write concern is rejected at construction.
 * Inserts never overwrite a different document. A replay of an identical insert succeeds. An explicit delete
 * followed by an insert replaces the document or creates it. An update fails when its document is missing.
 */
public final class MongoEntityMapper implements EntityMapper {
    private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final ReplaceOptions REPLACE_EXISTING = new ReplaceOptions(), REPLACE_OR_CREATE = new ReplaceOptions().upsert(true);
    private static final System.Logger LOG = System.getLogger("cn.managame.data.mongo");
    private final MongoDatabase database;
    private final CodecRegistry codecRegistry;
    private final boolean createMissing;
    private final ConcurrentHashMap<EntityType, CollectionMapping> collections = new ConcurrentHashMap<>();

    /** Creates a non-unique index on the group fields if no existing index covers group lookups. */
    public MongoEntityMapper(MongoDatabase database) {
        this(Objects.requireNonNull(database, "database"), database.getCodecRegistry());
    }

    /** {@code database} may be null for a mapper that only encodes and decodes. */
    MongoEntityMapper(MongoDatabase database, CodecRegistry codecRegistry) { this(database, codecRegistry, true); }

    private MongoEntityMapper(MongoDatabase database, CodecRegistry codecRegistry, boolean createMissing) {
        if (database != null && !database.getWriteConcern().isAcknowledged())
            throw new IllegalArgumentException("MongoEntityMapper requires acknowledged writes");
        this.database = database;
        this.codecRegistry = codecRegistry;
        this.createMissing = createMissing;
    }

    /** A mapper with the setting the constructor leaves at its default. */
    public static Builder builder(MongoDatabase database) { return new Builder(Objects.requireNonNull(database, "database")); }

    public static final class Builder {
        private final MongoDatabase database;
        private boolean createMissing = true;

        private Builder(MongoDatabase database) { this.database = database; }

        /**
         * Whether to create a non-unique index on just the group fields when no existing index starts with them.
         * True by default. With false the mapper only warns about a missing group index.
         * Preloaded repositories skip group index checks and creation.
         * MongoDB creates collections and fields by itself.
         */
        public Builder createMissing(boolean create) {
            createMissing = create;
            return this;
        }

        public MongoEntityMapper build() { return new MongoEntityMapper(database, database.getCodecRegistry(), createMissing); }
    }

    /**
     * Maps {@code type}'s fields to document fields, and for an on-demand grouped type creates the group index its collection
     * lacks, unless told not to. IllegalArgumentException when the class has no {@code @Collection}, two fields of one
     * name, a collection the mapper cannot recreate, or a field the codec registry cannot save.
     * DataException ({@code DATA_LOAD_FAILED}) when the index cannot be created.
     */
    @Override public void prepare(EntityType type) {
        CollectionMapping mapping = new CollectionMapping(type);
        if (database != null && !type.preloaded() && !mapping.groupFields.isEmpty()) createGroupIndex(mapping);
        collections.put(type, mapping);
    }

    private void createGroupIndex(CollectionMapping mapping) {
        BsonDocument keys = new BsonDocument();
        for (MongoField field : mapping.groupFields) keys.append(field.name, new BsonInt32(1));
        try {
            try (var indexes = mapping.collection.listIndexes(BsonDocument.class).iterator()) {
                while (indexes.hasNext()) {
                    BsonDocument index = indexes.next();
                    if (index.containsKey("partialFilterExpression") || index.containsKey("sparse") && index.getBoolean("sparse").getValue()) continue;
                    List<String> fields = new ArrayList<>(index.getDocument("key").keySet());
                    if (fields.size() >= keys.size() && keys.keySet().equals(Set.copyOf(fields.subList(0, keys.size())))) return;
                }
            }
            if (!createMissing) {
                LOG.log(System.Logger.Level.WARNING, "Collection " + mapping.name + " has no index that starts with " + keys.keySet()
                        + ": every load of a group reads the whole collection");
                return;
            }
            // A partial index on the same fields may already have MongoDB's default name.
            mapping.collection.createIndex(keys, new IndexOptions().name("idx_" + mapping.name));
            LOG.log(System.Logger.Level.INFO, "Created group index for collection " + mapping.name + " on " + keys.keySet());
        } catch (RuntimeException e) {
            if (!createMissing) {   // nothing was to be created: the indexes could not be read, which is no reason to fail
                LOG.log(System.Logger.Level.DEBUG, () -> "cannot read the indexes of collection " + mapping.name + ": " + e);
                return;
            }
            throw new DataException(DATA_LOAD_FAILED, "cannot create group index for collection " + mapping.name + " on " + keys.keySet()
                    + "; give the account the right to, or build the mapper with createMissing(false)", e);
        }
    }

    @Override public Object load(EntityType type, Object id) {
        EntityKeys.requireId(type.id(), id);
        CollectionMapping mapping = mappingOf(type);
        return mapping.decode(mapping.collection.find(byId(mapping.idField.codec.encode(id))).first());
    }

    /** Every document of the collection. */
    @Override public List<Object> loadTable(EntityType type) {
        CollectionMapping mapping = mappingOf(type);
        return mapping.read(mapping.collection.find());
    }

    @Override public List<Object> loadGroup(EntityType type, GroupKeys key) {
        EntityKeys.requireGroupKey(type, key);
        CollectionMapping mapping = mappingOf(type);
        BsonDocument filter = new BsonDocument(MongoValueCodec.capacity(key.size()));
        for (int i = 0; i < key.size(); i++) {
            MongoField field = mapping.groupFields.get(i);
            filter.append(field.name, field.codec.encode(key.valueAt(i)));
        }
        return mapping.read(mapping.collection.find(filter));
    }

    /** An update that finds fewer documents than it replaces fails as a whole; split into single writes, the missing one is reported. */
    @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch) {
        CollectionMapping mapping = mappingOf(type);
        switch (operation) {
            case INSERT -> mapping.insert(batch);
            case DELETE_INSERT -> mapping.collection.bulkWrite(mapping.replaces(batch, REPLACE_OR_CREATE));
            case UPDATE -> {
                BulkWriteResult result = mapping.collection.bulkWrite(mapping.replaces(batch, REPLACE_EXISTING));
                if (result.getMatchedCount() != batch.size())
                    throw new IllegalStateException("UPDATE of " + mapping.name + " matched " + result.getMatchedCount()
                            + " of " + batch.size() + " documents");
            }
            case DELETE -> {
                if (batch.size() == 1) {
                    mapping.collection.deleteOne(byId(mapping.encodedId(batch.getFirst())));
                } else {
                    BsonArray ids = new BsonArray(batch.size());
                    for (Change change : batch) ids.add(mapping.encodedId(change));
                    mapping.collection.deleteMany(byId(new BsonDocument(2).append("$in", ids)));
                }
            }
            case LOG_INSERT -> throw new IllegalArgumentException(operation.name());
        }
    }

    /** A write concern error can mean the server applied the batch but could not confirm it. */
    @Override public boolean isRetryable(Throwable failure) {
        return RetryableFailures.isRetryable(failure, cause -> cause instanceof MongoSocketException
                || cause instanceof MongoTimeoutException || cause instanceof MongoExecutionTimeoutException
                || cause instanceof MongoNotPrimaryException || cause instanceof MongoNodeIsRecoveringException
                || cause instanceof MongoConnectionPoolClearedException || cause instanceof MongoServerUnavailableException
                || cause instanceof MongoWriteConcernException
                || cause instanceof MongoBulkWriteException bulk && bulk.getWriteConcernError() != null
                || cause instanceof MongoException mongo && mongo.hasErrorLabel("RetryableWriteError"));
    }

    BsonDocument encode(EntityType type, Object entity) {
        record Row(Object id, Object entity) implements Change {}
        return mappingOf(type).encode(new Row(type.id().get(entity), entity));
    }

    Object decode(EntityType type, BsonDocument document) { return mappingOf(type).decode(document); }

    private CollectionMapping mappingOf(EntityType type) {
        CollectionMapping mapping = collections.get(type);
        if (mapping == null) throw new IllegalStateException(type + " was not prepared by this mapper");
        return mapping;
    }

    private static BsonDocument byId(BsonValue id) { return new BsonDocument(2).append("_id", id); }

    private record MongoField(EntityField field, String name, MongoValueCodec codec, boolean key) {}

    /** One entity type's collection and how its fields map to document fields. */
    private final class CollectionMapping {
        final EntityType type;
        final String name;
        final MongoCollection<BsonDocument> collection;
        final List<MongoField> fields, groupFields;
        final MongoField idField;
        final int capacity;

        CollectionMapping(EntityType type) {
            this.type = type;
            Collection annotation = type.entityClass().getAnnotation(Collection.class);
            if (annotation == null) throw new IllegalArgumentException(type + " needs @Collection to be kept in MongoDB");
            name = checkName(annotation.name());
            collection = database == null ? null : database.getCollection(name, BsonDocument.class);
            List<MongoField> mapped = new ArrayList<>();
            Set<String> names = new HashSet<>();
            for (EntityField field : type.fields()) {
                Field rename = field.field().getAnnotation(Field.class);
                boolean isId = field == type.id();
                if (isId && rename != null && !rename.name().equals("_id"))
                    throw new IllegalArgumentException("@Id " + field.field() + " is always saved as _id");
                String fieldName = isId ? "_id" : checkName(rename == null ? snakeCase(field.name()) : rename.name());
                if (!names.add(fieldName)) throw new IllegalArgumentException(type + " has two fields named " + fieldName);
                try {
                    boolean key = isId || type.groupKeys().contains(field) || type.mapKeys().contains(field);
                    mapped.add(new MongoField(field, fieldName, MongoValueCodec.of(field.valueType(), codecRegistry), key));
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException("cannot save " + field.field() + " in MongoDB", e);
                }
            }
            fields = List.copyOf(mapped);
            capacity = MongoValueCodec.capacity(fields.size());
            idField = fieldOf(type.id());
            groupFields = type.groupKeys().stream().map(this::fieldOf).toList();
        }

        BsonValue encodedId(Change change) {
            return idField.codec.encode(EntityKeys.requireId(type.id(), change.id()));
        }

        BsonDocument encode(Change change) {
            BsonDocument document = new BsonDocument(capacity);
            for (MongoField field : fields) {
                try {
                    Object value = field.key ? change.value(type, field.field) : field.field.get(change.entity());
                    if (field.key && value == null) throw new IllegalArgumentException("null BSON key " + field.name);
                    if (field == idField && !EntityKeys.requireId(type.id(), value).equals(change.id()))
                        throw new IllegalArgumentException(type + " document does not match @Id " + change.id());
                    document.append(field.name, field.codec.encode(value));
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException("cannot encode " + field.field.field() + " as BSON", e);
                }
            }
            return document;
        }

        List<Object> read(FindIterable<BsonDocument> query) {
            List<Object> entities = new ArrayList<>();
            try (var cursor = query.iterator()) {
                while (cursor.hasNext()) entities.add(decode(cursor.next()));
            }
            return entities;
        }

        Object decode(BsonDocument document) {
            if (document == null) return null;
            Object entity = type.newInstance();
            for (MongoField field : fields) {
                BsonValue value = document.get(field.name);
                if (field.key && (value == null || value.isNull()))
                    throw new IllegalArgumentException("missing or null BSON key " + field.field.field());
                if (value == null) continue;
                Object decoded;
                try {
                    decoded = field.codec.decode(value);
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException("cannot decode " + field.field.field() + " from BSON", e);
                }
                if (field == idField) EntityKeys.requireId(type.id(), decoded);
                if (decoded == null && (Map.class.isAssignableFrom(field.field.type())
                        || java.util.Collection.class.isAssignableFrom(field.field.type()))) continue;
                field.field.set(entity, decoded);
            }
            return entity;
        }

        void insert(List<? extends Change> batch) {
            var documents = new ArrayList<BsonDocument>(batch.size());
            for (Change change : batch) documents.add(encode(change));
            insertDocuments(documents);
        }

        /** Keep the encoded documents for retries. Business threads may have changed the entities meanwhile. */
        private void insertDocuments(List<BsonDocument> documents) {
            try {
                collection.insertMany(documents);
            } catch (MongoException failure) {
                int inserted = 0;
                if (failure instanceof MongoBulkWriteException bulk && bulk.getWriteConcernError() == null
                        && bulk.getWriteErrors().size() == 1) {
                    var error = bulk.getWriteErrors().getFirst();
                    // Ordered insertMany stops at the first error. Only trust an acknowledged, contiguous prefix.
                    if (bulk.getWriteResult().wasAcknowledged() && error.getIndex() < documents.size()
                            && error.getIndex() == bulk.getWriteResult().getInsertedCount()) inserted = error.getIndex();
                    if (documents.size() == 1 && error.getCategory() == ErrorCategory.DUPLICATE_KEY) {
                        checkDuplicate(documents.getFirst(), bulk);
                        return;
                    }
                }
                throw new InsertFailureException(failure, inserted, () -> insertDocuments(documents),
                        i -> insertDocuments(List.of(documents.get(i))));
            }
        }

        /** A duplicate is a definite rejection. Only the read may need retrying, never the insert. */
        private void checkDuplicate(BsonDocument document, MongoBulkWriteException duplicate) {
            Runnable retry = () -> checkDuplicate(document, duplicate);
            BsonDocument stored;
            try {
                stored = collection.find(byId(document.get("_id"))).first();
            } catch (RuntimeException unreadable) {
                throw new InsertFailureException(unreadable, IdCheck.FAILED, retry);
            }
            if (document.equals(stored)) return;
            // A different unique index can reject the insert even when this id is free.
            throw new InsertFailureException(duplicate, stored == null ? IdCheck.ABSENT : IdCheck.PRESENT, retry);
        }

        List<WriteModel<BsonDocument>> replaces(List<? extends Change> batch, ReplaceOptions options) {
            List<WriteModel<BsonDocument>> models = new ArrayList<>(batch.size());
            for (Change change : batch) {
                BsonDocument document = encode(change);
                models.add(new ReplaceOneModel<>(byId(document.get("_id")), document, options));
            }
            return models;
        }

        private MongoField fieldOf(EntityField field) {
            for (MongoField mapped : fields) if (mapped.field == field) return mapped;
            throw new IllegalStateException("no document field for " + field.field());
        }
    }

    private static String checkName(String name) {
        if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("not a usable MongoDB name: " + name);
        return name;
    }

    private static String snakeCase(String name) {
        return name.replaceAll("([A-Z]+)([A-Z][a-z])", "$1_$2").replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase(Locale.ROOT);
    }
}
