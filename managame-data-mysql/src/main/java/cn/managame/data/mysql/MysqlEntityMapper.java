package cn.managame.data.mysql;

import cn.managame.data.DataOperation;
import cn.managame.data.GroupKeys;
import cn.managame.data.internal.EntityKeys;
import cn.managame.data.mysql.annotation.Column;
import cn.managame.data.mysql.annotation.Table;
import cn.managame.data.spi.Change;
import cn.managame.data.spi.EntityField;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;

/**
 * Keeps entities in one MySQL database, each entity type in its {@link Table}, a column per saved field named after
 * the field in snake case or by {@link Column}. While GameData is built, {@link #prepare} creates what a table lacks:
 * the table itself, non-id columns for new fields, and a non-unique index on the group columns alone.
 * All key columns must be NOT NULL and every primitive column needs a non-null DEFAULT.
 * Existing tables need a primary or unique key on the full id alone. String ids and group keys must use
 * variable-length columns with utf8mb4_0900_bin collation. These checks apply even with schema creation off.
 * It never drops or changes anything. A mapper built with {@code createMissing(false)} creates nothing
 * and leaves the tables to the application. A field is kept by the rules, a scalar as a column of its own type and
 * anything else as JSON, unless the application's {@code columnCodecs} gives it a {@link ColumnCodec}. Add
 * {@code rewriteBatchedStatements=true}, {@code cachePrepStmts=true} and {@code prepStmtCacheSqlLimit=1000000} to the
 * JDBC URL (the README has the measurements), and keep the pool larger than GameData's write threads plus the loads
 * that run at once.
 *
 * <p>One transaction per batch. Grouped types use batched updates by id to avoid resending immutable keys.
 * Other types use a batched upsert when every unique key identifies the id. Updates by id insert any missing
 * rows in the same transaction. Rebuild the mapper after changing a table's indexes.
 */
public final class MysqlEntityMapper implements EntityMapper {
    /** Fixed widths let the connection cache the SQL for batch updates and deletes. */
    private static final int SMALL_BATCH = 32, LARGE_BATCH = 100;
    // A short batch is cheaper as individual updates than padding a full VALUES table.
    private static final int MIN_JOIN_ROWS = 8;
    private final DataSource dataSource;
    private final JsonCodec jsonCodec;
    private final Function<EntityField, ColumnCodec> columnCodecs;
    private final boolean createMissing;
    private final ConcurrentHashMap<EntityType, TableMapping> tables = new ConcurrentHashMap<>();
    /** Whether the JDBC URL has been looked at; read and set while GameData is built, on its one thread. */
    private boolean urlChecked;

    /** For entities whose fields are all scalars; creates what its tables lack. */
    public MysqlEntityMapper(DataSource dataSource) { this(dataSource, null); }

    /**
     * Creates what its tables lack; {@link #builder} has the other settings.
     *
     * @param jsonCodec encodes the fields that are not scalars, or null when no entity has one
     */
    public MysqlEntityMapper(DataSource dataSource, JsonCodec jsonCodec) { this(dataSource, jsonCodec, field -> null, true); }

    private MysqlEntityMapper(DataSource dataSource, JsonCodec jsonCodec, Function<EntityField, ColumnCodec> columnCodecs, boolean createMissing) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.jsonCodec = jsonCodec;
        this.columnCodecs = columnCodecs;
        this.createMissing = createMissing;
    }

    /** A mapper with settings the constructors leave at their defaults: codecs of its own for fields, tables it does not touch. */
    public static Builder builder(DataSource dataSource) { return new Builder(Objects.requireNonNull(dataSource, "dataSource")); }

    public static final class Builder {
        private final DataSource dataSource;
        private JsonCodec jsonCodec;
        private Function<EntityField, ColumnCodec> columnCodecs = field -> null;
        private boolean createMissing = true;

        private Builder(DataSource dataSource) { this.dataSource = dataSource; }

        /** Encodes the fields that are neither scalars nor have a codec of their own; none by default, for entities without such a field. */
        public Builder json(JsonCodec codec) {
            jsonCodec = Objects.requireNonNull(codec, "codec");
            return this;
        }

        /**
         * How fields are kept otherwise than by the rules: asked once for each field of each entity type while GameData
         * is built, with the field's name, type and Java field, so it can go by any of them or by an annotation of the
         * application's own; it returns the field's {@link ColumnCodec}, or null for a field kept by the rules. Not
         * asked for the id or a group or map key, which are always kept as they are.
         */
        public Builder columnCodecs(Function<EntityField, ColumnCodec> codecs) {
            columnCodecs = Objects.requireNonNull(codecs, "codecs");
            return this;
        }

        /**
         * Whether the mapper creates what its tables lack while GameData is built: a table, non-id columns for new
         * fields, a non-unique index on just the group columns. True by default. It never drops or
         * changes anything. With false the tables are the application's alone: a missing table or column fails the
         * build, and a grouped type's table without an index on its group columns is warned of.
         */
        public Builder createMissing(boolean create) {
            createMissing = create;
            return this;
        }

        public MysqlEntityMapper build() { return new MysqlEntityMapper(dataSource, jsonCodec, columnCodecs, createMissing); }
    }

    /**
     * Builds the statements of {@code type}'s table, creates what the table lacks unless told not to, and reads it
     * once. IllegalArgumentException when the class has no {@code @Table} or two columns of one name,
     * IllegalStateException for a JSON field without a JsonCodec, and DataException ({@code DATA_LOAD_FAILED}) when the
     * table or a column cannot be created or read.
     */
    @Override public void prepare(EntityType type) {
        if (!urlChecked) {
            urlChecked = true;
            Jdbc.warnUnlessBatchesAreRewritten(dataSource);
        }
        tables.put(type, new TableMapping(type));
    }

    @Override public Object load(EntityType type, Object id) throws SQLException {
        EntityKeys.requireId(type.id(), id);
        TableMapping mapping = mappingOf(type);
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(mapping.selectById)) {
            statement.setObject(1, id);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() ? mapping.readEntity(resultSet) : null;
            }
        }
    }

    @Override public List<Object> loadGroup(EntityType type, GroupKeys key) throws SQLException {
        EntityKeys.requireGroupKey(type, key);
        TableMapping mapping = mappingOf(type);
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(mapping.selectByGroup)) {
            for (int i = 0; i < key.size(); i++) statement.setObject(i + 1, key.valueAt(i));
            List<Object> entities = new ArrayList<>();
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) entities.add(mapping.readEntity(resultSet));
            }
            return entities;
        }
    }

    /** One SELECT of the whole table. */
    @Override public List<Object> loadTable(EntityType type) throws SQLException {
        TableMapping mapping = mappingOf(type);
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(mapping.selectFrom)) {
            List<Object> entities = new ArrayList<>();
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) entities.add(mapping.readEntity(resultSet));
            }
            return entities;
        }
    }

    /** Encodes every row before the transaction starts, so a value that cannot be encoded never touches the table. */
    @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch) throws SQLException {
        TableMapping mapping = mappingOf(type);
        switch (operation) {
            case INSERT -> {
                List<Object[]> rows = mapping.encodeRows(mapping.columns, batch);
                Jdbc.inTransaction(dataSource, connection -> Jdbc.executeBatch(connection, mapping.insert, rows));
            }
            case UPDATE -> {
                List<Object[]> rows = mapping.encodeRows(mapping.updateColumns, batch);
                Jdbc.inTransaction(dataSource, connection -> mapping.update(connection, rows, batch));
            }
            case DELETE -> {
                for (Change change : batch) EntityKeys.requireId(type.id(), change.id());
                Jdbc.inTransaction(dataSource, connection -> mapping.delete(connection, batch));
            }
            case DELETE_INSERT -> {
                List<Object[]> rows = mapping.encodeRows(mapping.columns, batch);
                Jdbc.inTransaction(dataSource, connection -> {
                    mapping.delete(connection, batch);
                    Jdbc.executeBatch(connection, mapping.insert, rows);
                });
            }
            case LOG_INSERT -> throw new IllegalArgumentException(operation.name());
        }
    }

    private TableMapping mappingOf(EntityType type) {
        TableMapping mapping = tables.get(type);
        if (mapping == null) throw new IllegalStateException(type + " was not prepared by this mapper");
        return mapping;
    }

    private record BatchSql(int width, String delete, String existingIds, String join) {}

    /** One entity type's table: its columns and statements. */
    private final class TableMapping {
        final EntityType type;
        final String table, selectFrom, selectById, selectByGroup, insert, delete, update;
        final BatchSql small, large;
        final MysqlSchema.UpdateMode mode;
        final List<MysqlColumn> columns, updateColumns;
        final MysqlColumn idColumn;

        TableMapping(EntityType type) {
            this.type = type;
            Table annotation = type.entityClass().getAnnotation(Table.class);
            if (annotation == null) throw new IllegalArgumentException(type + " needs @Table to be kept in MySQL");
            table = MysqlColumn.checkName(annotation.name());
            columns = Jdbc.columns(type, jsonCodec, columnCodecs);
            idColumn = columnOf(type.id());
            List<MysqlColumn> groups = type.groupKeys().stream().map(this::columnOf).toList();
            mode = MysqlSchema.prepare(dataSource, table, columns, idColumn, groups, createMissing);
            List<MysqlColumn> updated = columns.stream().filter(column -> !column.key).toList();
            selectFrom = "SELECT " + Jdbc.columnList(columns) + " FROM " + MysqlColumn.quote(table);
            selectById = selectFrom + " WHERE " + idColumn.quotedName() + " = ?";
            delete = "DELETE FROM " + MysqlColumn.quote(table) + " WHERE " + idColumn.quotedName() + " = ?";
            selectByGroup = groups.isEmpty() ? null : selectFrom + " WHERE "
                    + groups.stream().map(column -> column.quotedName() + " = ?").collect(Collectors.joining(" AND "));
            insert = Jdbc.insertSql(table, columns);
            if (updated.isEmpty() || mode == MysqlSchema.UpdateMode.UPSERT) {
                updateColumns = columns;
                update = updated.isEmpty() ? null : insert + " ON DUPLICATE KEY UPDATE "
                        + updated.stream().map(column -> column.quotedName() + " = VALUES(" + column.quotedName() + ")").collect(Collectors.joining(", "));
            } else {
                updateColumns = new ArrayList<>(updated);
                updateColumns.add(idColumn);
                update = "UPDATE " + MysqlColumn.quote(table) + " SET "
                        + updated.stream().map(column -> column.quotedName() + " = ?").collect(Collectors.joining(", "))
                        + " WHERE " + idColumn.quotedName() + " = ?";
            }
            small = batchSql(SMALL_BATCH);
            large = batchSql(LARGE_BATCH);
        }

        BatchSql sqlFor(int count) { return count <= SMALL_BATCH ? small : large; }

        private BatchSql batchSql(int width) {
            String byIds = " WHERE " + idColumn.quotedName() + " IN (" + String.join(", ", Collections.nCopies(width, "?")) + ")";
            String from = " FROM " + MysqlColumn.quote(table) + byIds;
            String existing = mode == MysqlSchema.UpdateMode.UPSERT && update != null ? null : "SELECT " + idColumn.quotedName() + from;
            String join = mode == MysqlSchema.UpdateMode.JOIN && update != null ? joinSql(width) : null;
            return new BatchSql(width, "DELETE" + from, existing, join);
        }

        Object readEntity(ResultSet resultSet) throws SQLException {
            Object entity = type.newInstance();
            for (int i = 0; i < columns.size(); i++) columns.get(i).read(entity, resultSet, i + 1);
            return entity;
        }

        List<Object[]> encodeRows(List<MysqlColumn> encoded, List<? extends Change> batch) {
            List<Object[]> rows = new ArrayList<>(batch.size());
            int id = encoded.indexOf(idColumn);
            for (Change change : batch) {
                Object[] row = Jdbc.encodeRow(encoded, change.entity());
                if (!row[id].equals(change.id()))
                    throw new IllegalArgumentException(type + " row does not match @Id " + change.id());
                rows.add(row);
            }
            return rows;
        }

        /** Match integral ids exactly even with server-side parameters and ids beyond double precision. */
        String joinSql(int width) {
            int id = updateColumns.size() - 1;
            String row = "ROW(" + "?,".repeat(id) + "CAST(? AS SIGNED))";
            List<String> assignments = new ArrayList<>(id);
            for (int i = 0; i < id; i++) assignments.add("t." + updateColumns.get(i).quotedName() + " = v.column_" + i);
            return "UPDATE " + MysqlColumn.quote(table) + " t JOIN (VALUES "
                    + String.join(",", Collections.nCopies(width, row)) + ") v ON t." + idColumn.quotedName()
                    + " = v.column_" + id + " SET " + String.join(", ", assignments);
        }

        /** One UPDATE per statement. Padding with nulls adds no matches on the primary key. */
        void updateJoined(Connection connection, List<Object[]> rows, List<? extends Change> batch) throws SQLException {
            BatchSql sql = sqlFor(rows.size());
            try (PreparedStatement statement = connection.prepareStatement(sql.join)) {
                for (int from = 0; from < rows.size(); from += sql.width) {
                    int end = Math.min(from + sql.width, rows.size()), parameter = 1;
                    for (int i = from; i < end; i++)
                        for (Object value : rows.get(i)) statement.setObject(parameter++, value);
                    while (parameter <= sql.width * updateColumns.size()) statement.setObject(parameter++, null);
                    if (statement.executeUpdate() < end - from) {
                        var part = batch.subList(from, end);
                        insertMissing(connection, part, rows.subList(from, end), missingIds(connection, part));
                    }
                }
            }
        }

        /** Zero may mean the values were unchanged. A driver may also return SUCCESS_NO_INFO. */
        void update(Connection connection, List<Object[]> rows, List<? extends Change> batch) throws SQLException {
            if (update == null) {
                // A key-only entity still needs a row.
                insertMissing(connection, batch, rows, missingIds(connection, batch));
                return;
            }
            if (mode == MysqlSchema.UpdateMode.UPSERT) {
                Jdbc.executeBatch(connection, update, rows);
                return;
            }
            if (mode == MysqlSchema.UpdateMode.JOIN && rows.size() >= MIN_JOIN_ROWS) {
                updateJoined(connection, rows, batch);
                return;
            }
            int[] counts = Jdbc.executeBatch(connection, update, rows);
            List<Change> uncertain = null;
            for (int i = 0; i < counts.length; i++) {
                if (counts[i] > 0) continue;
                if (counts[i] == Statement.EXECUTE_FAILED) throw new SQLException("UPDATE failed on " + table);
                if (uncertain == null) uncertain = new ArrayList<>();
                uncertain.add(batch.get(i));
            }
            if (uncertain != null) insertMissing(connection, batch, rows, missingIds(connection, uncertain));
        }

        private Set<Object> missingIds(Connection connection, List<? extends Change> uncertain) throws SQLException {
            Set<Object> missing = HashSet.newHashSet(uncertain.size());
            for (Change change : uncertain) missing.add(change.id());
            BatchSql sql = sqlFor(uncertain.size());
            try (PreparedStatement check = connection.prepareStatement(sql.existingIds)) {
                for (int from = 0; from < uncertain.size(); from += sql.width) {
                    bindIds(check, uncertain, from, sql.width);
                    try (ResultSet result = check.executeQuery()) {
                        while (result.next()) missing.remove(idColumn.decode(result, 1));
                    }
                }
            }
            return missing;
        }

        private void insertMissing(Connection connection, List<? extends Change> batch, List<Object[]> rows, Set<Object> ids) throws SQLException {
            if (ids.isEmpty()) return;
            List<Object[]> missing = new ArrayList<>(ids.size());
            for (int i = 0; i < batch.size(); i++) {
                Change change = batch.get(i);
                if (ids.contains(change.id())) missing.add(insertRow(change, rows.get(i)));
            }
            Jdbc.executeBatch(connection, insert, missing);
        }

        /** UPDATE binds mutable columns in field order followed by id. Only immutable keys can be absent. */
        private Object[] insertRow(Change change, Object[] updated) {
            if (updateColumns == columns) return updated;
            Object[] row = new Object[columns.size()];
            for (int i = 0, next = 0; i < row.length; i++) {
                MysqlColumn column = columns.get(i);
                if (column == idColumn) row[i] = change.id();
                else if (column == updateColumns.get(next)) row[i] = updated[next++];
                else row[i] = column.encode(change.entity());
            }
            return row;
        }

        /** Reuse one IN statement for a batch, including the deletes before a group's replacements. */
        void delete(Connection connection, List<? extends Change> batch) throws SQLException {
            BatchSql sql = sqlFor(batch.size());
            int width = batch.size() == 1 ? 1 : sql.width;
            try (PreparedStatement statement = connection.prepareStatement(width == 1 ? delete : sql.delete)) {
                for (int from = 0; from < batch.size(); from += width) {
                    bindIds(statement, batch, from, width);
                    statement.addBatch();
                }
                statement.executeBatch();
            }
        }

        private static void bindIds(PreparedStatement statement, List<? extends Change> batch, int from, int width) throws SQLException {
            for (int i = 0; i < width; i++) statement.setObject(i + 1, batch.get(Math.min(from + i, batch.size() - 1)).id());
        }

        private MysqlColumn columnOf(EntityField field) {
            for (MysqlColumn column : columns) if (column.field == field) return column;
            throw new IllegalStateException("no column for " + field.field());
        }
    }
}
