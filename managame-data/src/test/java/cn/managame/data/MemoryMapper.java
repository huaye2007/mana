package cn.managame.data;

import cn.managame.data.spi.Change;
import cn.managame.data.spi.EntityField;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import cn.managame.data.spi.UnknownWriteResultException;
import java.net.ConnectException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

/**
 * An EntityMapper over maps in memory that behaves as a database does: it keeps copies of the rows it is given, loads
 * new instances, writes a batch all or nothing, refuses to insert an id twice, to update a missing row or to put two
 * rows of a group at one map key, as a table's unique key does, and can be told
 * to be unreachable, to refuse every write, to lose the acknowledgement of its next write, to refuse rows as bad data,
 * or to hold a write between reading its entities and storing them.
 */
class MemoryMapper implements EntityMapper {
    private final Map<EntityType, Map<Object, Map<String, Object>>> tables = new HashMap<>();
    /** Writes of the next batch fail as from a database that cannot be reached. */
    volatile boolean unreachable;
    /** The next batch is written, but its caller sees the connection fail, as when an acknowledgement is lost. */
    volatile boolean failAfterNextWrite;
    /** Rows this predicate accepts are refused as bad data. */
    volatile Predicate<Object> badRows = entity -> false;
    /** Every write is refused with an error no mapper knows, as by a database that answers but cannot write now. */
    volatile boolean readOnly;
    /** Writes so far that have read their entities. */
    final AtomicInteger writes = new AtomicInteger();
    /** When set, every write waits for it to open after reading its entities, before it stores them. */
    volatile CountDownLatch writeGate;
    /** Loads so far, of single entities and of groups. */
    final AtomicInteger loads = new AtomicInteger();
    /** When set, every load waits for it to open, outside this mapper's lock. */
    volatile CountDownLatch loadGate;
    /** Loads of several ids at once so far, not counted among {@code loads}, and the ids the last one was asked for. */
    final AtomicInteger bulkLoads = new AtomicInteger();
    volatile List<Object> lastBulkIds = List.of();

    /** Loads of whole tables so far. */
    final AtomicInteger tableLoads = new AtomicInteger();

    /** Keeps the rows a GameData built earlier on this mapper left for the class, as a database keeps them for a restart. */
    @Override public synchronized void prepare(EntityType type) {
        Map<Object, Map<String, Object>> rows = new LinkedHashMap<>();
        for (var tableIterator = tables.entrySet().iterator(); tableIterator.hasNext(); ) {
            var table = tableIterator.next();
            if (table.getKey().entityClass() != type.entityClass()) continue;
            rows.putAll(table.getValue());
            tableIterator.remove();
        }
        tables.put(type, rows);
    }

    @Override public synchronized List<Object> loadTable(EntityType type) throws ConnectException {
        tableLoads.incrementAndGet();
        if (unreachable) throw new ConnectException("the database cannot be reached");
        List<Object> entities = new ArrayList<>();
        for (Map<String, Object> row : tables.get(type).values()) entities.add(entityOf(type, row));
        return entities;
    }

    @Override public Object load(EntityType type, Object id) throws ConnectException, InterruptedException {
        waitAtGate();
        return loadNow(type, id);
    }

    private synchronized Object loadNow(EntityType type, Object id) throws ConnectException {
        if (unreachable) throw new ConnectException("the database cannot be reached");
        Map<String, Object> row = tables.get(type).get(id);
        return row == null ? null : entityOf(type, row);
    }

    @Override public List<Object> loadAll(EntityType type, Collection<?> ids) throws ConnectException, InterruptedException {
        bulkLoads.incrementAndGet();
        lastBulkIds = List.copyOf(ids);
        CountDownLatch gate = loadGate;
        if (gate != null) gate.await();
        return loadAllNow(type, ids);
    }

    private synchronized List<Object> loadAllNow(EntityType type, Collection<?> ids) throws ConnectException {
        if (unreachable) throw new ConnectException("the database cannot be reached");
        List<Object> entities = new ArrayList<>();
        for (Object id : ids) {
            Map<String, Object> row = tables.get(type).get(id);
            if (row != null) entities.add(entityOf(type, row));
        }
        return entities;
    }

    @Override public List<Object> loadGroup(EntityType type, GroupKeys key) throws ConnectException, InterruptedException {
        waitAtGate();
        return loadGroupNow(type, key);
    }

    private void waitAtGate() throws InterruptedException {
        loads.incrementAndGet();
        CountDownLatch gate = loadGate;
        if (gate != null) gate.await();
    }

    private synchronized List<Object> loadGroupNow(EntityType type, GroupKeys key) throws ConnectException {
        if (unreachable) throw new ConnectException("the database cannot be reached");
        List<Object> entities = new ArrayList<>();
        for (Map<String, Object> row : tables.get(type).values()) {
            boolean inGroup = true;
            for (int i = 0; i < key.size(); i++) inGroup &= key.valueAt(i).equals(row.get(type.groupKeys().get(i).name()));
            if (inGroup) entities.add(entityOf(type, row));
        }
        return entities;
    }

    /** Reads the entities first, as a mapper encodes its rows before it sends them, then waits at the write gate. */
    @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch) throws ConnectException, InterruptedException {
        List<Map<String, Object>> read = new ArrayList<>(batch.size());
        for (Change change : batch) read.add(change.entity() == null ? null : rowOf(type, change.entity()));
        writes.incrementAndGet();
        CountDownLatch gate = writeGate;
        if (gate != null) gate.await();
        store(type, operation, batch, read);
    }

    private synchronized void store(EntityType type, DataOperation operation, List<? extends Change> batch, List<Map<String, Object>> read) throws ConnectException {
        if (unreachable) throw new ConnectException("the database cannot be reached");
        if (readOnly) throw new IllegalStateException("the database is read-only");
        // The batch goes into a copy, which becomes the table only when every row of it went in.
        Map<Object, Map<String, Object>> rows = new LinkedHashMap<>(tables.get(type));
        // A replacement deletes the batch's rows and then inserts them, as MySQL's mapper does in one transaction.
        if (operation == DataOperation.DELETE_INSERT) for (Change change : batch) rows.remove(change.id());
        for (int i = 0; i < batch.size(); i++) {
            Object id = batch.get(i).id();
            if (operation == DataOperation.DELETE) {
                rows.remove(id);
                continue;
            }
            if (badRows.test(batch.get(i).entity())) throw new IllegalArgumentException("bad row " + id);
            if (operation == DataOperation.INSERT && rows.containsKey(id)) throw new IllegalStateException("duplicate id " + id);
            if (operation == DataOperation.UPDATE && !rows.containsKey(id)) throw new IllegalStateException("no row " + id);
            Map<String, Object> row = read.get(i);
            for (Map.Entry<Object, Map<String, Object>> other : rows.entrySet())
                if (!other.getKey().equals(id) && sameMapKeyInOneGroup(type, other.getValue(), row))
                    throw new IllegalStateException("the map key of " + id + " is that of " + other.getKey() + " in its group");
            rows.put(id, row);
        }
        tables.put(type, rows);
        if (failAfterNextWrite) {
            failAfterNextWrite = false;
            throw new UnknownWriteResultException(new ConnectException("connection lost before the write was acknowledged"));
        }
    }

    /** Whether two rows of a grouped type are in one group at one map key, which a table's unique key refuses. */
    private static boolean sameMapKeyInOneGroup(EntityType type, Map<String, Object> one, Map<String, Object> other) {
        if (type.groupKeys().isEmpty()) return false;
        for (EntityField key : type.groupKeys()) if (!one.get(key.name()).equals(other.get(key.name()))) return false;
        for (EntityField key : type.mapKeys()) if (!one.get(key.name()).equals(other.get(key.name()))) return false;
        return true;
    }

    /** The stored rows of a type, oldest first, each by field name. */
    synchronized List<Map<String, Object>> rows(Class<?> entityClass) {
        for (Map.Entry<EntityType, Map<Object, Map<String, Object>>> table : tables.entrySet())
            if (table.getKey().entityClass() == entityClass) return List.copyOf(table.getValue().values());
        throw new IllegalArgumentException("no table for " + entityClass);
    }

    /** Stores a row as the application would have written it before this process started. */
    synchronized void put(Class<?> entityClass, Object entity) {
        for (Map.Entry<EntityType, Map<Object, Map<String, Object>>> table : tables.entrySet())
            if (table.getKey().entityClass() == entityClass) table.getValue().put(table.getKey().id().get(entity), rowOf(table.getKey(), entity));
    }

    /** Removes a row as another process would. */
    synchronized void remove(Class<?> entityClass, Object id) {
        for (Map.Entry<EntityType, Map<Object, Map<String, Object>>> table : tables.entrySet())
            if (table.getKey().entityClass() == entityClass) table.getValue().remove(id);
    }

    private static Map<String, Object> rowOf(EntityType type, Object entity) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (EntityField field : type.fields()) row.put(field.name(), copy(field.get(entity)));
        return row;
    }

    @SuppressWarnings("unchecked")
    private static Object entityOf(EntityType type, Map<String, Object> row) {
        Object entity = type.newInstance();
        for (EntityField field : type.fields()) {
            Object value = copy(row.get(field.name())), initial = field.get(entity);
            if (value instanceof Map<?, ?> map && initial instanceof Map<?, ?> target) ((Map<Object, Object>) target).putAll(map);
            else if (value instanceof Collection<?> values && initial instanceof Collection<?> target) ((Collection<Object>) target).addAll(values);
            else field.set(entity, value);
        }
        return entity;
    }

    private static Object copy(Object value) {
        if (value instanceof Map<?, ?> map) return new LinkedHashMap<>(map);
        if (value instanceof Collection<?> values) return new ArrayList<>(values);
        return value;
    }
}
