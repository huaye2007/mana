package cn.managame.data.mysql;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static cn.managame.data.mysql.Jdbc.columnList;

import cn.managame.data.DataException;
import cn.managame.data.spi.EntityType;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.sql.DataSource;

/** Table setup and index inspection, only while preparing a mapper or log writer. */
final class MysqlSchema {
    private static final System.Logger LOG = System.getLogger("cn.managame.data.mysql");

    private MysqlSchema() {}

    static UpdateMode prepare(DataSource source, String table, List<MysqlColumn> columns, MysqlColumn id,
                              List<MysqlColumn> groups, boolean create) {
        try (Connection connection = source.getConnection()) {
            Map<String, MysqlColumn> keys = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            keys.put(id.name, id);
            for (MysqlColumn group : groups) keys.put(group.name, group);
            Set<String> stringKeys = new HashSet<>();
            if ("MySQL".equals(connection.getMetaData().getDatabaseProductName())) {
                for (MysqlColumn key : keys.values()) if (key.field.type() == String.class) stringKeys.add(key.name);
            }

            String primary = id.name.toLowerCase(Locale.ROOT);
            Set<String> existing = create ? existingColumns(connection, table, keys) : null;
            if (create && existing == null) {
                String sql = "CREATE TABLE IF NOT EXISTS " + MysqlColumn.quote(table) + " ("
                        + columns.stream().map(column -> column.definition(stringKeys.contains(column.name))).collect(Collectors.joining(", "))
                        + ", PRIMARY KEY (" + id.quotedName() + "))";
                execute(connection, sql);
                LOG.log(System.Logger.Level.INFO, "Created table " + table);
            } else if (existing != null && !existing.contains(primary)) {
                throw new DataException(DATA_LOAD_FAILED, "Table " + table + " lacks @Id column " + id.name
                        + ". Populate unique ids before starting GameData", null);
            }

            List<Index> indexes = indexes(connection, table);
            if (!indexes.contains(new Index(true, List.of(primary))))
                throw new DataException(DATA_LOAD_FAILED, "Table " + table + " needs a primary or unique key on @Id column "
                        + id.name + " alone", null);
            if (!stringKeys.isEmpty()) checkStringKeys(connection, table, stringKeys);
            if (existing != null) addMissingColumns(connection, table, columns, existing, stringKeys);
            readColumns(connection, table, columnList(columns), keys);

            if (!groups.isEmpty()) checkGroupIndex(connection, table, indexes, groups, create);
            else if (indexes.stream().allMatch(index -> !index.unique || index.columns.contains(primary))) return UpdateMode.UPSERT;
            return updateById(connection, id);
        } catch (SQLException e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot prepare table " + table + ": " + e.getMessage(), e);
        }
    }

    /** Reads no row, but fails when the table or a column does not exist, so a mapping that does not fit fails the build. */
    static void checkColumnsExist(DataSource dataSource, String table, List<MysqlColumn> columns) {
        try (Connection connection = dataSource.getConnection()) {
            readColumns(connection, table, columnList(columns), Map.of());
        } catch (SQLException e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot read table " + table, e);
        }
    }

    /** Validate existing keys before adding any columns, and check the final mapping even with creation disabled. */
    private static Set<String> readColumns(Connection connection, String table, String projection,
                                           Map<String, MysqlColumn> keys) throws SQLException {
        String sql = "SELECT " + projection + " FROM " + MysqlColumn.quote(table) + " WHERE 1 = 0";
        try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            ResultSetMetaData meta = rows.getMetaData();
            Set<String> names = new HashSet<>();
            for (int i = 1; i <= meta.getColumnCount(); i++) {
                String name = meta.getColumnName(i);
                names.add(name.toLowerCase(Locale.ROOT));
                MysqlColumn column = keys.get(name);
                if (column == null) continue;
                // Binding a number against a text column can match both "1" and "01".
                boolean text = column.field.type() == String.class;
                boolean compatible = switch (meta.getColumnType(i)) {
                    case Types.TINYINT, Types.SMALLINT, Types.INTEGER, Types.BIGINT -> !text;
                    case Types.VARCHAR, Types.LONGVARCHAR, Types.NVARCHAR, Types.LONGNVARCHAR -> text;
                    default -> false;
                };
                if (!compatible)
                    throw new DataException(DATA_LOAD_FAILED, "Lookup key " + table + "." + column.name
                            + " has type " + meta.getColumnTypeName(i) + ", expected "
                            + (text ? "a variable-length string" : "an integer"), null);
            }
            return names;
        }
    }

    private static void addMissingColumns(Connection connection, String table, List<MysqlColumn> columns,
                                          Set<String> existing, Set<String> stringKeys) throws SQLException {
        boolean addedStringKey = false;
        for (MysqlColumn column : columns) {
            if (existing.contains(column.name.toLowerCase(Locale.ROOT))) continue;
            boolean stringKey = stringKeys.contains(column.name);
            addedStringKey |= stringKey;
            String sql = "ALTER TABLE " + MysqlColumn.quote(table) + " ADD COLUMN " + column.definition(stringKey);
            if (executeUnlessThere(connection, sql, 1060, "42S21"))
                LOG.log(System.Logger.Level.INFO, "Added column " + column.name + " to table " + table);
        }
        if (addedStringKey) checkStringKeys(connection, table, stringKeys);
    }

    private static void checkStringKeys(Connection connection, String table, Set<String> keys) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("SHOW FULL COLUMNS FROM " + MysqlColumn.quote(table))) {
            while (rows.next()) {
                String name = rows.getString("Field");
                if (keys.stream().noneMatch(name::equalsIgnoreCase)) continue;
                if (!"utf8mb4_0900_bin".equalsIgnoreCase(rows.getString("Collation"))
                        || rows.getString("Type").toLowerCase(Locale.ROOT).startsWith("char("))
                    throw new DataException(DATA_LOAD_FAILED, "String lookup key " + table + "." + name
                            + " needs a variable-length column with utf8mb4_0900_bin collation", null);
            }
        }
    }

    enum UpdateMode { UPSERT, JOIN, BATCH }

    private static void checkGroupIndex(Connection connection, String table, List<Index> indexes,
                                        List<MysqlColumn> group, boolean create) throws SQLException {
        Set<String> prefix = group.stream().map(column -> column.name.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        if (indexes.stream().anyMatch(index -> index.startsWith(prefix))) return;
        if (create) {
            String name = "idx_" + table;
            String sql = "CREATE INDEX " + MysqlColumn.quote(name.substring(0, Math.min(64, name.length())))
                    + " ON " + MysqlColumn.quote(table) + " (" + columnList(group) + ")";
            if (executeUnlessThere(connection, sql, 1061, "42S11")) {
                LOG.log(System.Logger.Level.INFO, "Created group index on " + table + " (" + columnList(group) + ")");
                return;
            }
            indexes = indexes(connection, table); // Another process may have added an index.
            if (indexes.stream().anyMatch(index -> index.startsWith(prefix))) return;
        }
        LOG.log(System.Logger.Level.WARNING, "Table " + table + " has no index starting with " + prefix);
    }

    /** Updating by id avoids binding the immutable group columns on every update of a grouped row. */
    private static UpdateMode updateById(Connection connection, MysqlColumn id) {
        Class<?> key = EntityType.boxed(id.field.type());
        try {
            if ((key == Long.class || key == Integer.class) && supportsValues(connection.getMetaData())) return UpdateMode.JOIN;
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.WARNING, "Cannot check support for VALUES, using updates by id", e);
        }
        return UpdateMode.BATCH;
    }

    private record Index(boolean unique, List<String> columns) {
        boolean startsWith(Set<String> prefix) {
            return columns.size() >= prefix.size() && Set.copyOf(columns.subList(0, prefix.size())).equals(prefix);
        }
    }

    /** Read ordered index columns once for both group lookups and the choice of update statement. */
    private static List<Index> indexes(Connection connection, String table) throws SQLException {
        Map<String, TreeMap<Integer, String>> columns = new HashMap<>();
        Set<String> unique = new HashSet<>();
        // JDBC getIndexInfo does not distinguish a prefix of an id from the whole id. A prefix can
        // collide on a different row during an upsert, so count only full columns as identifying a row.
        DatabaseMetaData metadata = connection.getMetaData();
        boolean mysql = "MySQL".equals(metadata.getDatabaseProductName());
        try (Statement statement = mysql ? connection.createStatement() : null;
             ResultSet rows = mysql ? statement.executeQuery("SHOW INDEX FROM " + MysqlColumn.quote(table))
                     : metadata.getIndexInfo(connection.getCatalog(), connection.getSchema(), table, false, true)) {
            while (rows.next()) {
                String name = rows.getString(mysql ? "Key_name" : "INDEX_NAME"), column = rows.getString("COLUMN_NAME");
                if (name == null) continue;
                if (!rows.getBoolean("NON_UNIQUE")) {
                    unique.add(name);
                    if (mysql && rows.getObject("Sub_part") != null) column = null;
                }
                int position = rows.getInt(mysql ? "Seq_in_index" : "ORDINAL_POSITION");
                columns.computeIfAbsent(name, ignored -> new TreeMap<>()).put(position,
                        column == null ? "" : column.toLowerCase(Locale.ROOT));
            }
        }
        List<Index> indexes = new ArrayList<>();
        columns.forEach((name, ordered) -> indexes.add(new Index(unique.contains(name), List.copyOf(ordered.values()))));
        return indexes;
    }

    /** MySQL added VALUES ROW as a table constructor in 8.0.19. */
    private static boolean supportsValues(DatabaseMetaData metadata) throws SQLException {
        if (!"MySQL".equals(metadata.getDatabaseProductName())) return false;
        int major = metadata.getDatabaseMajorVersion();
        if (major != 8) return major > 8;
        if (metadata.getDatabaseMinorVersion() > 0) return true;
        String[] version = metadata.getDatabaseProductVersion().split("\\D+");
        return version.length >= 3 && Integer.parseInt(version[2]) >= 19;
    }

    /** The table's column names in lower case, or null when there is no such table. */
    private static Set<String> existingColumns(Connection connection, String table, Map<String, MysqlColumn> keys) throws SQLException {
        try {
            return readColumns(connection, table, "*", keys);
        } catch (SQLException e) {
            // MySQL's "no such table" (1146, SQLState 42S02)
            if (e.getErrorCode() == 1146 || "42S02".equals(e.getSQLState())) return null;
            throw e;
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /**
     * Executes a statement that adds a column or an index; false, doing nothing, when the database answers that it is
     * there already (MySQL's {@code errorCode}, or {@code sqlState}), as when another process added it at the same time.
     */
    private static boolean executeUnlessThere(Connection connection, String sql, int errorCode, String sqlState) throws SQLException {
        try {
            execute(connection, sql);
            return true;
        } catch (SQLException e) {
            if (e.getErrorCode() == errorCode || sqlState.equals(e.getSQLState())) return false;
            throw e;
        }
    }
}
