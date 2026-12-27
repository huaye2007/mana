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
 * the table itself, non-id columns for new fields, and a non-unique group index for on-demand loads.
 * All key columns must be NOT NULL and every primitive column needs a non-null DEFAULT.
 * Existing tables need a primary or unique key on the full id alone. String ids and group keys must use
 * variable-length columns with utf8mb4_0900_bin collation. These checks apply even with schema creation off.
 * An explicit {@link Column#type()} can widen an unindexed, non-key String column. No column is narrowed or dropped.
 * A mapper built with {@code createMissing(false)} leaves all DDL to the application.
 * A field is kept by the rules, a scalar as a column of its own type and
 * anything else as JSON, unless the application's {@code columnCodecs} gives it a {@link ColumnCodec}. Add
 * {@code rewriteBatchedStatements=true}, {@code cachePrepStmts=true} and {@code prepStmtCacheSqlLimit=1000000} to the
 * JDBC URL (the README has the measurements), and keep the pool larger than GameData's write threads plus the loads
 * that run at once.
 *
 * <p>One transaction per batch. Updates write mutable columns by id. A missing row fails the batch,
 * so the writer can isolate it. An unchanged row is a successful update.
 */
public final class MysqlEntityMapper implements EntityMapper {
    /** Precompute one SQL template per row count, bounded independently of GameData's batch size. */
    private static final int MAX_ROWS = 100;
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
         * By default the mapper creates missing tables, non-id columns and indexes for on-demand groups at build.
         * It also widens explicitly typed ordinary String columns as described in {@link Column#type()}.
         * With false the tables are the application's alone. A missing table or column fails the
         * build, and only on-demand groups need a group index. Preloaded tables still require an id index.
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
            return mapping.readEntities(statement);
        }
    }

    /** One SELECT of the whole table. */
    @Override public List<Object> loadTable(EntityType type) throws SQLException {
        TableMapping mapping = mappingOf(type);
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(mapping.selectFrom)) {
            return mapping.readEntities(statement);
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
                if (mapping.update == null) {
                    for (Change change : batch) mapping.checkId(change, change.value(type, type.id()));
                    Jdbc.inTransaction(dataSource, connection -> mapping.requireRows(connection, batch));
                } else {
                    List<Object[]> rows = mapping.encodeRows(mapping.updateColumns, batch);
                    Jdbc.inTransaction(dataSource, connection -> mapping.update(connection, rows, batch));
                }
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

    private record BatchSql(String delete, String existingIds, String update) {}

    @FunctionalInterface
    private interface BatchAction {
        void execute(PreparedStatement statement, int from, int count) throws SQLException;
    }

    /** One entity type's table: its columns and statements. */
    private final class TableMapping {
        final EntityType type;
        final String table, selectFrom, selectById, selectByGroup, insert, update;
        final boolean joinedUpdates;
        final BatchSql[] batches = new BatchSql[MAX_ROWS + 1];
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
            joinedUpdates = MysqlSchema.prepare(dataSource, table, columns, idColumn, type.preloaded() ? List.of() : groups, createMissing);
            List<MysqlColumn> updated = columns.stream().filter(column -> !column.key).toList();
            selectFrom = "SELECT " + Jdbc.columnList(columns) + " FROM " + MysqlColumn.quote(table);
            selectById = selectFrom + " WHERE " + idColumn.quotedName() + " = ?";
            selectByGroup = groups.isEmpty() ? null : selectFrom + " WHERE "
                    + groups.stream().map(column -> column.quotedName() + " = ?").collect(Collectors.joining(" AND "));
            insert = Jdbc.insertSql(table, columns);
            updateColumns = new ArrayList<>(updated);
            updateColumns.add(idColumn);
            update = updated.isEmpty() ? null : "UPDATE " + MysqlColumn.quote(table) + " SET "
                    + updated.stream().map(column -> column.quotedName() + " = ?").collect(Collectors.joining(", "))
                    + " WHERE " + idColumn.quotedName() + " = ?";
            for (int count = 1; count <= MAX_ROWS; count++) {
                String predicate = count == 1 ? " = ?" : " IN (" + String.join(", ", Collections.nCopies(count, "?")) + ")";
                String from = " FROM " + MysqlColumn.quote(table) + " WHERE " + idColumn.quotedName() + predicate;
                String sql = joinedUpdates && count > 1 && update != null ? joinSql(count) : update;
                batches[count] = new BatchSql("DELETE" + from, "SELECT " + idColumn.quotedName() + from, sql);
            }
        }

        List<Object> readEntities(PreparedStatement statement) throws SQLException {
            List<Object> rows = new ArrayList<>();
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) rows.add(readEntity(resultSet));
            }
            return rows;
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
                Object[] row = new Object[encoded.size()];
                for (int i = 0; i < row.length; i++) {
                    MysqlColumn column = encoded.get(i);
                    row[i] = column.key ? change.value(type, column.field) : column.encode(change.entity());
                }
                checkId(change, row[id]);
                rows.add(row);
            }
            return rows;
        }

        private void checkId(Change change, Object value) {
            if (!EntityKeys.requireId(type.id(), value).equals(change.id()))
                throw new IllegalArgumentException(type + " row does not match @Id " + change.id());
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

        /** Use the same statement for all full parts of this batch, then the exact SQL for any remainder. */
        private void executeBatches(Connection connection, int size, Function<BatchSql, String> sql, BatchAction action) throws SQLException {
            for (int from = 0; from < size; ) {
                int count = Math.min(MAX_ROWS, size - from);
                try (PreparedStatement statement = connection.prepareStatement(sql.apply(batches[count]))) {
                    do {
                        action.execute(statement, from, count);
                        from += count;
                    } while (size - from >= count);
                }
            }
        }

        void update(Connection connection, List<Object[]> rows, List<? extends Change> batch) throws SQLException {
            if (!joinedUpdates) {
                updateById(connection, rows, batch);
                return;
            }
            executeBatches(connection, rows.size(), BatchSql::update, (statement, from, count) -> {
                int parameter = 1;
                for (int i = from; i < from + count; i++)
                    for (Object value : rows.get(i)) statement.setObject(parameter++, value);
                if (statement.executeUpdate() < count) requireRows(connection, batch.subList(from, from + count));
            });
        }

        private void updateById(Connection connection, List<Object[]> rows, List<? extends Change> batch) throws SQLException {
            int[] counts = Jdbc.executeBatch(connection, update, rows);
            List<Change> uncertain = null;
            for (int i = 0; i < counts.length; i++) {
                if (counts[i] > 0) continue;
                if (counts[i] == Statement.EXECUTE_FAILED) throw new SQLException("UPDATE failed on " + table);
                if (uncertain == null) uncertain = new ArrayList<>();
                uncertain.add(batch.get(i));
            }
            if (uncertain != null) requireRows(connection, uncertain);
        }

        /** Zero can mean unchanged, and SUCCESS_NO_INFO does not establish whether a row matched. */
        private void requireRows(Connection connection, List<? extends Change> uncertain) throws SQLException {
            Set<Object> missing = HashSet.newHashSet(uncertain.size());
            for (Change change : uncertain) missing.add(change.id());
            executeBatches(connection, uncertain.size(), BatchSql::existingIds, (check, from, count) -> {
                bindIds(check, uncertain, from, count);
                try (ResultSet result = check.executeQuery()) {
                    while (result.next()) missing.remove(idColumn.decode(result, 1));
                }
            });
            if (!missing.isEmpty()) throw new SQLException("UPDATE of " + table + " found no row for @Id " + missing);
        }

        void delete(Connection connection, List<? extends Change> batch) throws SQLException {
            executeBatches(connection, batch.size(), BatchSql::delete, (statement, from, count) -> {
                bindIds(statement, batch, from, count);
                statement.executeUpdate();
            });
        }

        private static void bindIds(PreparedStatement statement, List<? extends Change> batch, int from, int count) throws SQLException {
            for (int i = 0; i < count; i++) statement.setObject(i + 1, batch.get(from + i).id());
        }

        private MysqlColumn columnOf(EntityField field) {
            for (MysqlColumn column : columns) if (column.field == field) return column;
            throw new IllegalStateException("no column for " + field.field());
        }
    }
}
