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
        try (Connection connection = source.getConnection()) {
            if (create) createMissing(connection, table, columns, id);
            checkColumnsExist(connection, table, columns);
            List<Index> indexes;
            try {
                indexes = indexes(connection, table);
                if (!groups.isEmpty()) indexes = checkGroupIndex(connection, table, indexes, groups, keys, create);
            } catch (SQLException e) {
                if (create && !groups.isEmpty()) throw e;
                LOG.log(System.Logger.Level.WARNING, "Cannot check indexes of " + table + ", using updates by id", e);
                return UpdateMode.BATCH;
            }
            return updateMode(connection, id, indexes);
        } catch (SQLException e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot prepare table " + table, e);
        }
    }

    /** Reads no row, but fails when the table or a column does not exist, so a mapping that does not fit fails the build. */
    static void checkColumnsExist(DataSource dataSource, String table, List<MysqlColumn> columns) {
        try (Connection connection = dataSource.getConnection()) {
            checkColumnsExist(connection, table, columns);
        } catch (SQLException e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot read table " + table, e);
        }
    }

    private static void checkColumnsExist(Connection connection, String table, List<MysqlColumn> columns) {
        String sql = "SELECT " + columnList(columns) + " FROM " + MysqlColumn.quote(table) + " WHERE 1 = 0";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeQuery().close();
        } catch (SQLException e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot read table " + table + ": " + sql, e);
        }
    }

    /**
     * Creates what an entity's table lacks, and nothing else: the table itself with its primary key, the columns of
     * fields added since it was created. A column of another type, or one no field has, stays as it is. DataException
     * ({@code DATA_LOAD_FAILED}) when the database refuses, such as an account without the right to.
     */
    private static void createMissing(Connection connection, String table, List<MysqlColumn> columns, MysqlColumn idColumn) {
        String sql = "SELECT * FROM " + MysqlColumn.quote(table);
        try {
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
        } catch (SQLException e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot create what table " + table + " lacks: " + sql
                    + "; give the account the right to, or build the mapper with createMissing(false)", e);
        }
    }

    enum UpdateMode { UPSERT, JOIN, BATCH }

    private static List<Index> checkGroupIndex(Connection connection, String table, List<Index> indexes,
                                               List<MysqlColumn> group, List<MysqlColumn> keys, boolean create) throws SQLException {
        List<MysqlColumn> columns = new ArrayList<>(group);
        columns.addAll(keys);
        List<String> names = columns.stream().map(column -> column.name.toLowerCase(Locale.ROOT)).toList();
        Set<String> prefix = Set.copyOf(names.subList(0, group.size()));
        if (create && indexes.stream().noneMatch(index -> index.startsWith(prefix))) {
            String name = "uk_" + table;
            String sql = "CREATE UNIQUE INDEX " + MysqlColumn.quote(name.substring(0, Math.min(64, name.length())))
                    + " ON " + MysqlColumn.quote(table) + " (" + columnList(columns) + ")";
            if (executeUnlessThere(connection, sql, 1061, "42S11")) {
                LOG.log(System.Logger.Level.INFO, "Created the unique key of table " + table + " on " + names);
                indexes.add(new Index(true, names));
            } else indexes = indexes(connection, table); // Another process may have added an index.
        }
        if (indexes.stream().noneMatch(index -> index.startsWith(prefix)))
            LOG.log(System.Logger.Level.WARNING, "Table " + table + " has no index starting with " + prefix);
        Set<String> wanted = Set.copyOf(names);
        if (indexes.stream().noneMatch(index -> index.unique && Set.copyOf(index.columns).equals(wanted)))
            LOG.log(System.Logger.Level.WARNING, "Table " + table + " has no unique key on " + wanted);
        return indexes;
    }

    /** A batch upsert is safe only if every unique constraint identifies the same id. */
    private static UpdateMode updateMode(Connection connection, MysqlColumn id, List<Index> indexes) {
        String primary = id.name.toLowerCase(Locale.ROOT);
        List<Index> unique = indexes.stream().filter(Index::unique).toList();
        if (unique.contains(new Index(true, List.of(primary))) && unique.stream().allMatch(index -> index.columns.contains(primary)))
            return UpdateMode.UPSERT;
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
        try (ResultSet rows = connection.getMetaData().getIndexInfo(connection.getCatalog(), connection.getSchema(), table, false, true)) {
            while (rows.next()) {
                String name = rows.getString("INDEX_NAME"), column = rows.getString("COLUMN_NAME");
                if (name == null) continue;
                if (!rows.getBoolean("NON_UNIQUE")) unique.add(name);
                columns.computeIfAbsent(name, ignored -> new TreeMap<>()).put(rows.getInt("ORDINAL_POSITION"),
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
