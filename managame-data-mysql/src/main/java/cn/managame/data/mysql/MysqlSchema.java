package cn.managame.data.mysql;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static cn.managame.data.mysql.Jdbc.columnList;

import cn.managame.data.DataException;
import cn.managame.data.mysql.annotation.Column;
import cn.managame.data.spi.EntityType;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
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
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.sql.DataSource;

/** Table setup and index inspection, only while preparing a mapper or log writer. */
final class MysqlSchema {
    private static final System.Logger LOG = System.getLogger("cn.managame.data.mysql");

    private MysqlSchema() {}

    /** Returns whether this table supports joined updates by id. */
    static boolean prepare(DataSource source, String table, List<MysqlColumn> columns, MysqlColumn id,
                              List<MysqlColumn> groups, boolean create) {
        try (Connection connection = source.getConnection()) {
            Map<String, MysqlColumn> keys = keys(columns);
            Set<String> stringKeys = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            if ("MySQL".equals(connection.getMetaData().getDatabaseProductName()))
                for (MysqlColumn key : keys.values())
                    if (key.lookup && key.field.type() == String.class) stringKeys.add(key.name);

            if (create && !tableExists(connection, table)) {
                String sql = "CREATE TABLE IF NOT EXISTS " + MysqlColumn.quote(table) + " ("
                        + columns.stream().map(column -> column.definition(stringKeys.contains(column.name))).collect(Collectors.joining(", "))
                        + ", PRIMARY KEY (" + id.quotedName() + "))";
                execute(connection, sql);
                LOG.log(System.Logger.Level.INFO, "Created table " + table);
            }

            String primary = id.name.toLowerCase(Locale.ROOT);
            Set<String> existing = readColumns(connection, table, create ? "*" : columnList(columns), keys);
            if (!existing.contains(primary)) {
                throw new DataException(DATA_LOAD_FAILED, "Table " + table + " lacks @Id column " + id.name
                        + ". Populate unique ids before starting GameData", null);
            }

            List<Index> indexes = indexes(connection, table);
            if (!indexes.contains(new Index(true, List.of(primary))))
                throw new DataException(DATA_LOAD_FAILED, "Table " + table + " needs a primary or unique key on @Id column "
                        + id.name + " alone", null);
            Map<String, String> targets = create ? textTargets(columns, indexes) : Map.of();
            prepareDefinitions(connection, table, columns, stringKeys, targets);
            if (create && addMissingColumns(connection, table, columns, existing, stringKeys)) {
                readColumns(connection, table, columnList(columns), keys);
                prepareDefinitions(connection, table, columns, stringKeys, Map.of());
            }

            if (!groups.isEmpty()) checkGroupIndex(connection, table, indexes, groups, create);
            return canJoin(connection, id);
        } catch (SQLException e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot prepare table " + table + ": " + e.getMessage(), e);
        }
    }

    /** Reads no row, but fails when the table or a column does not exist, so a mapping that does not fit fails the build. */
    static void checkColumnsExist(DataSource dataSource, String table, List<MysqlColumn> columns) {
        try (Connection connection = dataSource.getConnection()) {
            readColumns(connection, table, columnList(columns), keys(columns));
            prepareDefinitions(connection, table, columns, Set.of(), Map.of());
        } catch (SQLException e) {
            throw new DataException(DATA_LOAD_FAILED, "cannot read table " + table, e);
        }
    }

    private static Map<String, MysqlColumn> keys(List<MysqlColumn> columns) {
        Map<String, MysqlColumn> keys = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (MysqlColumn column : columns) if (column.key) keys.put(column.name, column);
        return keys;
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
                if (meta.isNullable(i) != ResultSetMetaData.columnNoNulls)
                    throw new DataException(DATA_LOAD_FAILED, "Key column " + table + "." + column.name + " must be NOT NULL", null);
                // Numeric conversion can merge distinct keys such as "1" and "01".
                Class<?> type = EntityType.boxed(column.field.type());
                if (!fitsKey(type, meta, i))
                    throw new DataException(DATA_LOAD_FAILED, "Key column " + table + "." + column.name
                            + " has type " + meta.getColumnTypeName(i) + ", expected "
                            + (type == String.class ? "a variable-length string" : "a signed integer covering " + type.getSimpleName()), null);
            }
            return names;
        }
    }

    private static boolean fitsKey(Class<?> type, ResultSetMetaData meta, int index) throws SQLException {
        int sqlType = meta.getColumnType(index);
        if (type == String.class) return sqlType == Types.VARCHAR || sqlType == Types.LONGVARCHAR
                || sqlType == Types.NVARCHAR || sqlType == Types.LONGNVARCHAR;
        if (!meta.isSigned(index)) return false;
        int bits = switch (sqlType) {
            case Types.TINYINT -> 8;
            case Types.SMALLINT -> 16;
            case Types.INTEGER -> "MEDIUMINT".equalsIgnoreCase(meta.getColumnTypeName(index)) ? 24 : 32;
            case Types.BIGINT -> 64;
            default -> 0;
        };
        return bits >= (type == Long.class ? Long.SIZE : type == Integer.class ? Integer.SIZE : type == Short.class ? Short.SIZE : Byte.SIZE);
    }

    private static boolean addMissingColumns(Connection connection, String table, List<MysqlColumn> columns,
                                             Set<String> existing, Set<String> stringKeys) throws SQLException {
        List<MysqlColumn> missing = columns.stream()
                .filter(column -> !existing.contains(column.name.toLowerCase(Locale.ROOT))).toList();
        if (missing.isEmpty()) return false;
        String definitions = missing.stream().map(column -> column.definition(stringKeys.contains(column.name)))
                .collect(Collectors.joining(", "));
        String sql = "ALTER TABLE " + MysqlColumn.quote(table) + " ADD COLUMN (" + definitions + ")";
        try {
            execute(connection, sql);
            LOG.log(System.Logger.Level.INFO, () -> "Added columns " + columnList(missing) + " to table " + table);
        } catch (SQLSyntaxErrorException e) {
            // A concurrent builder might have added only some of our columns.
            Set<String> now = readColumns(connection, table, "*", Map.of());
            if (missing.stream().noneMatch(column -> now.contains(column.name.toLowerCase(Locale.ROOT)))) throw e;
            addMissingColumns(connection, table, missing, now, stringKeys);
        }
        return true;
    }

    /** Only an explicit text type on an ordinary String field can request a wider column. */
    private static Map<String, String> textTargets(List<MysqlColumn> columns, List<Index> indexes) {
        Map<String, String> targets = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (MysqlColumn column : columns) {
            if (column.key || column.field.type() != String.class) continue;
            Column annotation = column.field.field().getAnnotation(Column.class);
            if (annotation == null || annotation.type().isBlank()) continue;
            String target = annotation.type().strip().toUpperCase(Locale.ROOT);
            if (textRank(target) > 0) targets.put(column.name, target);
        }
        for (Index index : indexes) for (String name : index.columns) targets.remove(name);
        return targets;
    }

    private static final Pattern VARCHAR = Pattern.compile("VARCHAR\\s*\\(\\s*([0-9]{1,5})\\s*\\)");

    /** Only the order matters. Every legal MySQL VARCHAR fits in TEXT with the same character set. */
    private static int textRank(String type) {
        return switch (type) {
            case "TEXT" -> 65_536;
            case "MEDIUMTEXT" -> 65_537;
            case "LONGTEXT" -> 65_538;
            default -> {
                var match = VARCHAR.matcher(type);
                int length = match.matches() ? Integer.parseInt(match.group(1)) : -1;
                yield length <= 65_535 ? length : -1;
            }
        };
    }

    /** Check the entire table before executing any widening. MySQL can rebuild once for all changes. */
    private static void prepareDefinitions(Connection connection, String table, List<MysqlColumn> columns,
                                           Set<String> stringKeys, Map<String, String> targets) throws SQLException {
        Set<String> primitives = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        for (MysqlColumn column : columns) if (column.field.type().isPrimitive()) primitives.add(column.name);
        if (primitives.isEmpty() && stringKeys.isEmpty() && targets.isEmpty()) return;
        DatabaseMetaData metadata = connection.getMetaData();
        boolean mysql = "MySQL".equals(metadata.getDatabaseProductName());
        List<String> changes = new ArrayList<>();
        try (Statement statement = mysql ? connection.createStatement() : null;
             ResultSet rows = mysql ? statement.executeQuery("SELECT COLUMN_NAME, COLUMN_TYPE, COLUMN_DEFAULT AS COLUMN_DEF,"
                     + " IS_NULLABLE, CHARACTER_SET_NAME, COLLATION_NAME, COLUMN_COMMENT, EXTRA,"
                     + " FIND_IN_SET('NO_BACKSLASH_ESCAPES', @@SESSION.sql_mode) AS no_escapes"
                     + " FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = '" + table + "'")
                     : metadata.getColumns(connection.getCatalog(), connection.getSchema(), table, null)) {
            while (rows.next()) {
                if (!mysql && !table.equalsIgnoreCase(rows.getString("TABLE_NAME"))) continue;
                String name = rows.getString("COLUMN_NAME");
                if (primitives.contains(name)) {
                    String value = rows.getString("COLUMN_DEF");
                    if (value == null || value.equalsIgnoreCase("NULL"))
                        throw new DataException(DATA_LOAD_FAILED, "Primitive column " + table + "." + name + " needs a non-null DEFAULT", null);
                }
                if (stringKeys.contains(name) && (!"utf8mb4_0900_bin".equalsIgnoreCase(rows.getString("COLLATION_NAME"))
                        || rows.getString("COLUMN_TYPE").toLowerCase(Locale.ROOT).startsWith("char(")))
                    throw new DataException(DATA_LOAD_FAILED, "String lookup key " + table + "." + name
                            + " needs a variable-length column with utf8mb4_0900_bin collation", null);
                String target = targets.get(name);
                if (target == null) continue;
                if (mysql) {
                    int rank = textRank(rows.getString("COLUMN_TYPE").toUpperCase(Locale.ROOT));
                    if (rank < 0 || rank >= textRank(target)) continue;
                    String extra = rows.getString("EXTRA");
                    if (extra.isEmpty() || extra.equals("DEFAULT_GENERATED"))
                        changes.add("MODIFY COLUMN " + MysqlColumn.quote(name) + " " + target + attributes(rows, target));
                } else if (rows.getInt("DATA_TYPE") == Types.VARCHAR && rows.getInt("COLUMN_SIZE") < textRank(target)
                        && !"YES".equals(rows.getString("IS_GENERATEDCOLUMN"))) {
                    // H2 exposes the TEXT family as an unbounded VARCHAR and keeps attributes with SET DATA TYPE.
                    changes.add("ALTER COLUMN " + MysqlColumn.quote(name) + " SET DATA TYPE " + target);
                }
            }
        }
        if (changes.isEmpty()) return;
        String alter = "ALTER TABLE " + MysqlColumn.quote(table) + " ";
        if (mysql) execute(connection, alter + String.join(", ", changes));
        else for (String change : changes) execute(connection, alter + change);
        LOG.log(System.Logger.Level.INFO, "Widened text columns in " + table + " (" + changes.size() + ")");
    }

    /** MODIFY COLUMN drops attributes omitted from the definition. Keep the database's values. */
    private static String attributes(ResultSet row, String target) throws SQLException {
        String sql = " CHARACTER SET " + row.getString("CHARACTER_SET_NAME") + " COLLATE " + row.getString("COLLATION_NAME");
        if ("NO".equals(row.getString("IS_NULLABLE"))) sql += " NOT NULL";
        boolean escapes = !row.getBoolean("no_escapes");
        String value = row.getString("COLUMN_DEF");
        if (value != null) {
            if ("DEFAULT_GENERATED".equals(row.getString("EXTRA"))) {
                // MySQL escapes quotes and backslashes in the metadata for default expressions.
                sql += " DEFAULT (" + value.replace("\\'", "'").replace("\\\"", "\"").replace("\\\\", "\\") + ")";
            } else {
                String literal = quoted(value, escapes);
                sql += " DEFAULT " + (target.endsWith("TEXT") ? "(" + literal + ")" : literal);
            }
        }
        String comment = row.getString("COLUMN_COMMENT");
        if (!comment.isEmpty()) sql += " COMMENT " + quoted(comment, escapes);
        return sql;
    }

    private static String quoted(String value, boolean escapes) {
        if (escapes) value = value.replace("\\", "\\\\");
        return "'" + value.replace("'", "''") + "'";
    }

    private static void checkGroupIndex(Connection connection, String table, List<Index> indexes,
                                        List<MysqlColumn> group, boolean create) throws SQLException {
        Set<String> prefix = group.stream().map(column -> column.name.toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
        if (indexes.stream().anyMatch(index -> index.startsWith(prefix))) return;
        if (create) {
            String name = "idx_" + table;
            String sql = "CREATE INDEX " + MysqlColumn.quote(name.substring(0, Math.min(64, name.length())))
                    + " ON " + MysqlColumn.quote(table) + " (" + columnList(group) + ")";
            try {
                execute(connection, sql);
                LOG.log(System.Logger.Level.INFO, "Created group index on " + table + " (" + columnList(group) + ")");
            } catch (SQLSyntaxErrorException e) {
                if (indexes(connection, table).stream().noneMatch(index -> index.startsWith(prefix))) throw e;
            }
        } else LOG.log(System.Logger.Level.WARNING, "Table " + table + " has no index starting with " + prefix);
    }

    private static boolean canJoin(Connection connection, MysqlColumn id) {
        Class<?> key = EntityType.boxed(id.field.type());
        try {
            return (key == Long.class || key == Integer.class) && supportsValues(connection.getMetaData());
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.WARNING, "Cannot check support for VALUES, using updates by id", e);
            return false;
        }
    }

    private record Index(boolean unique, List<String> columns) {
        boolean startsWith(Set<String> prefix) {
            return columns.size() >= prefix.size() && Set.copyOf(columns.subList(0, prefix.size())).equals(prefix);
        }
    }

    /** Read ordered index columns once for both group lookups and id validation. */
    private static List<Index> indexes(Connection connection, String table) throws SQLException {
        Map<String, TreeMap<Integer, String>> columns = new HashMap<>();
        Set<String> unique = new HashSet<>();
        // JDBC getIndexInfo does not distinguish a prefix of an id from the whole id. Only full columns identify a row.
        DatabaseMetaData metadata = connection.getMetaData();
        boolean mysql = "MySQL".equals(metadata.getDatabaseProductName());
        try (Statement statement = mysql ? connection.createStatement() : null;
             ResultSet rows = mysql ? statement.executeQuery("SHOW INDEX FROM " + MysqlColumn.quote(table))
                     : metadata.getIndexInfo(connection.getCatalog(), connection.getSchema(), table, false, true)) {
            while (rows.next()) {
                String name = rows.getString(mysql ? "Key_name" : "INDEX_NAME"), column = rows.getString("COLUMN_NAME");
                if (name == null) continue;
                // A prefix still makes the column indexed, but cannot identify an id on its own.
                if (!rows.getBoolean("NON_UNIQUE") && (!mysql || rows.getObject("Sub_part") == null)) unique.add(name);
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

    /** JDBC treats underscores as wildcards in table patterns. Match the returned name as well. */
    static boolean tableExists(Connection connection, String table) throws SQLException {
        try (ResultSet tables = connection.getMetaData().getTables(connection.getCatalog(), connection.getSchema(), table, null)) {
            while (tables.next()) if (table.equalsIgnoreCase(tables.getString("TABLE_NAME"))) return true;
            return false;
        }
    }

    static void preparePartition(DataSource source, String base, String table) throws SQLException {
        try (Connection connection = source.getConnection()) {
            if (tableExists(connection, table)) return;
            execute(connection, "CREATE TABLE IF NOT EXISTS " + MysqlColumn.quote(table) + " LIKE " + MysqlColumn.quote(base));
            LOG.log(System.Logger.Level.INFO, "Created log table " + table + " like " + base);
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }
}
