package cn.managame.data.mysql;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static cn.managame.data.mysql.Jdbc.columnList;

import cn.managame.data.DataException;
import cn.managame.data.spi.EntityType;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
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
                              List<MysqlColumn> groups, List<MysqlColumn> keys, boolean create) {
        if (create) createMissing(source, table, columns, id, groups, keys);
        checkColumnsExist(source, table, columns);
        return checkIndexes(source, table, id, groups, keys);
    }

    /** Reads no row, but fails when the table or a column does not exist, so a mapping that does not fit fails the build. */
    static void checkColumnsExist(DataSource dataSource, String table, List<MysqlColumn> columns) {
        String sql = "SELECT " + columnList(columns) + " FROM " + MysqlColumn.quote(table) + " WHERE 1 = 0";
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeQuery().close();
        } catch (SQLException e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot read table " + table + ": " + sql, e);
        }
    }

    /**
     * Creates what an entity's table lacks, and nothing else: the table itself with its primary key, the columns of
     * fields added since it was created, and for a grouped type a unique key on its group and map key columns, unless
     * an index of the table already starts with the group columns, which every load of a group searches by. Nothing is
     * dropped or changed: a column of another type, or one no field has, stays as it is. DataException
     * ({@code DATA_LOAD_FAILED}) when the database refuses, such as an account without the right to.
     */
    private static void createMissing(DataSource dataSource, String table, List<MysqlColumn> columns, MysqlColumn idColumn,
                                      List<MysqlColumn> groupColumns, List<MysqlColumn> mapKeyColumns) {
        String sql = "SELECT * FROM " + MysqlColumn.quote(table);
        try (Connection connection = dataSource.getConnection()) {
            Set<String> existing = columnNames(connection, table);
            if (existing == null) {
                sql = "CREATE TABLE IF NOT EXISTS " + MysqlColumn.quote(table) + " ("
                        + columns.stream().map(column -> column.quotedName() + " " + column.definition).collect(Collectors.joining(", "))
                        + ", PRIMARY KEY (" + idColumn.quotedName() + "))";
                execute(connection, sql);
                LOG.log(System.Logger.Level.INFO, "Created table " + table);
            } else {
                for (MysqlColumn column : columns) {
                    if (existing.contains(column.name.toLowerCase(Locale.ROOT))) continue;
                    sql = "ALTER TABLE " + MysqlColumn.quote(table) + " ADD COLUMN " + column.quotedName() + " " + column.definition;
                    if (executeUnlessThere(connection, sql, 1060, "42S21"))
                        LOG.log(System.Logger.Level.INFO, "Added column " + column.name + " to table " + table);
                }
            }
            if (groupColumns.isEmpty() || hasIndexOn(connection, table, groupColumns)) return;
            List<MysqlColumn> unique = new ArrayList<>(groupColumns);
            unique.addAll(mapKeyColumns);
            String index = "uk_" + table;
            sql = "CREATE UNIQUE INDEX " + MysqlColumn.quote(index.length() > 64 ? index.substring(0, 64) : index) + " ON " + MysqlColumn.quote(table)
                    + " (" + columnList(unique) + ")";
            if (executeUnlessThere(connection, sql, 1061, "42S11"))
                LOG.log(System.Logger.Level.INFO, "Created the unique key of table " + table + " on (" + columnList(unique) + ")");
        } catch (SQLException e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot create what table " + table + " lacks: " + sql
                    + "; give the account the right to, or build the mapper with createMissing(false)", e);
        }
    }

    enum UpdateMode { UPSERT, JOIN, BATCH }

    /** A batch upsert is safe only if every unique constraint identifies the same id. */
    private static UpdateMode checkIndexes(DataSource dataSource, String table, MysqlColumn id, List<MysqlColumn> group, List<MysqlColumn> keys) {
        try (Connection connection = dataSource.getConnection()) {
            Set<String> wanted = new HashSet<>();
            for (MysqlColumn column : group) wanted.add(column.name.toLowerCase(Locale.ROOT));
            for (MysqlColumn column : keys) wanted.add(column.name.toLowerCase(Locale.ROOT));
            String primary = id.name.toLowerCase(Locale.ROOT);
            Map<String, Set<String>> unique = new HashMap<>();
            try (ResultSet indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), connection.getSchema(), table, true, false)) {
                while (indexes.next()) {
                    String name = indexes.getString("INDEX_NAME"), column = indexes.getString("COLUMN_NAME");
                    if (name == null || indexes.getBoolean("NON_UNIQUE")) continue;
                    unique.computeIfAbsent(name, ignored -> new HashSet<>()).add(column == null ? "" : column.toLowerCase(Locale.ROOT));
                }
            }
            if (!group.isEmpty()) {
                if (!hasIndexOn(connection, table, group))
                    LOG.log(System.Logger.Level.WARNING, "Table " + table + " has no index starting with (" + columnList(group) + ")");
                if (!unique.containsValue(wanted))
                    LOG.log(System.Logger.Level.WARNING, "Table " + table + " has no unique key on " + wanted);
            }
            if (unique.containsValue(Set.of(primary)) && unique.values().stream().allMatch(columns -> columns.contains(primary)))
                return UpdateMode.UPSERT;
            Class<?> key = EntityType.boxed(id.field.type());
            if ((key == Long.class || key == Integer.class) && supportsValues(connection.getMetaData())) return UpdateMode.JOIN;
            return UpdateMode.BATCH;
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.WARNING, "Cannot check the indexes of " + table + ", using updates by id", e);
            return UpdateMode.BATCH;
        }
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
    private static Set<String> columnNames(Connection connection, String table) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet none = statement.executeQuery("SELECT * FROM " + MysqlColumn.quote(table) + " WHERE 1 = 0")) {
            ResultSetMetaData metaData = none.getMetaData();
            Set<String> names = new HashSet<>();
            for (int i = 1; i <= metaData.getColumnCount(); i++) names.add(metaData.getColumnName(i).toLowerCase(Locale.ROOT));
            return names;
        } catch (SQLException e) {
            // MySQL's "no such table" (1146, SQLState 42S02)
            if (e.getErrorCode() == 1146 || "42S02".equals(e.getSQLState())) return null;
            throw e;
        }
    }

    /** Whether an index of the table starts with these columns, in any order among themselves. */
    private static boolean hasIndexOn(Connection connection, String table, List<MysqlColumn> columns) throws SQLException {
        Set<String> wanted = columns.stream().map(column -> column.name.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        Map<String, TreeMap<Integer, String>> columnsByIndex = new HashMap<>();
        try (ResultSet indexes = connection.getMetaData().getIndexInfo(connection.getCatalog(), connection.getSchema(), table, false, true)) {
            while (indexes.next()) {
                String index = indexes.getString("INDEX_NAME"), column = indexes.getString("COLUMN_NAME");
                if (index == null || column == null) continue;
                columnsByIndex.computeIfAbsent(index, name -> new TreeMap<>()).put(indexes.getInt("ORDINAL_POSITION"), column.toLowerCase(Locale.ROOT));
            }
        }
        for (TreeMap<Integer, String> ofIndex : columnsByIndex.values())
            if (ofIndex.size() >= wanted.size() && Set.copyOf(List.copyOf(ofIndex.values()).subList(0, wanted.size())).equals(wanted)) return true;
        return false;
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
