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
import java.util.List;
import java.util.Objects;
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
                    Jdbc.inTransaction(dataSource, connection -> mapping.requireRows(connection, batch, null));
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

    /** One entity type's table: its columns and statements. */
    private final class TableMapping {
        final EntityType type;
        final String table, selectFrom, selectById, selectByGroup, insert, update, delete, exists;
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
            MysqlSchema.prepare(dataSource, table, columns, idColumn, type.preloaded() ? List.of() : groups, createMissing);
            List<MysqlColumn> updated = columns.stream().filter(column -> !column.key).toList();
            String from = " FROM " + MysqlColumn.quote(table);
            String byId = " WHERE " + idColumn.quotedName() + " = ?";
            selectFrom = "SELECT " + Jdbc.columnList(columns) + from;
            selectById = selectFrom + byId;
            exists = "SELECT " + idColumn.quotedName() + from + byId;
            delete = "DELETE" + from + byId;
            selectByGroup = groups.isEmpty() ? null : selectFrom + " WHERE "
                    + groups.stream().map(column -> column.quotedName() + " = ?").collect(Collectors.joining(" AND "));
            insert = Jdbc.insertSql(table, columns);
            updateColumns = new ArrayList<>(updated);
            updateColumns.add(idColumn);
            update = updated.isEmpty() ? null : "UPDATE " + MysqlColumn.quote(table) + " SET "
                    + updated.stream().map(column -> column.quotedName() + " = ?").collect(Collectors.joining(", "))
                    + byId;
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

        void update(Connection connection, List<Object[]> rows, List<? extends Change> batch) throws SQLException {
            int[] counts = Jdbc.executeBatch(connection, update, rows);
            for (int count : counts) {
                if (count > 0) continue;
                requireRows(connection, batch, counts);
                return;
            }
        }

        /** Check key-only entities and uncertain results. Zero may mean an unchanged row. */
        private void requireRows(Connection connection, List<? extends Change> batch, int[] counts) throws SQLException {
            try (PreparedStatement check = connection.prepareStatement(exists)) {
                for (int i = 0; i < batch.size(); i++) {
                    if (counts != null && counts[i] > 0) continue;
                    if (counts != null && counts[i] == Statement.EXECUTE_FAILED) throw new SQLException("UPDATE failed on " + table);
                    Object id = batch.get(i).id();
                    check.setObject(1, id);
                    try (ResultSet result = check.executeQuery()) {
                        if (!result.next()) throw new SQLException("UPDATE of " + table + " found no row for @Id " + id);
                    }
                }
            }
        }

        void delete(Connection connection, List<? extends Change> batch) throws SQLException {
            try (PreparedStatement statement = connection.prepareStatement(delete)) {
                for (Change change : batch) {
                    statement.setObject(1, change.id());
                    statement.addBatch();
                }
                statement.executeBatch();
            }
        }

        private MysqlColumn columnOf(EntityField field) {
            for (MysqlColumn column : columns) if (column.field == field) return column;
            throw new IllegalStateException("no column for " + field.field());
        }
    }
}
