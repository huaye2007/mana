package cn.managame.data.mysql;

import cn.managame.data.spi.EntityField;
import cn.managame.data.spi.EntityType;
import cn.managame.data.spi.RetryableFailures;
import cn.managame.data.spi.UnknownWriteResultException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.SQLTransactionRollbackException;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.sql.DataSource;

/** What the MySQL entity mapper and log writer share at execution time. */
final class Jdbc {
    private static final System.Logger LOG = System.getLogger("cn.managame.data.mysql");
    /**
     * MySQL errors that say what the server cannot do now and nothing about the rows: the disk or a table full (1021,
     * 1114), out of memory or resources (1037, 1038, 1041), the user's connections or resources used up (1203, 1226),
     * read-only, as a primary is once another took over (1290, 1792, 1836), and a statement killed (1317).
     */
    private static final Set<Integer> SERVER_CANNOT_NOW = Set.of(1021, 1037, 1038, 1041, 1114, 1203, 1205, 1213, 1226, 1290, 1317, 1792, 1836);

    private Jdbc() {}

    /** Includes lock wait (1205) and deadlock (1213) even when the driver gives no SQL state. */
    static boolean isRetryable(Throwable failure) {
        return RetryableFailures.isRetryable(failure, cause ->
                cause instanceof SQLException sql && SERVER_CANNOT_NOW.contains(sql.getErrorCode()));
    }

    interface SqlWork {
        void run(Connection connection) throws SQLException;
    }

    /** Runs {@code work} in one transaction, rolled back when it fails. */
    static void inTransaction(DataSource dataSource, SqlWork work) throws SQLException {
        boolean committed = false;
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            if (autoCommit) connection.setAutoCommit(false);
            try {
                work.run(connection);
                commit(connection);
                committed = true;
            } catch (SQLException | RuntimeException | Error e) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    // Restoring auto-commit here could commit a partially written batch.
                    autoCommit = false;
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            } finally {
                try {
                    if (autoCommit) connection.setAutoCommit(true);
                } catch (SQLException e) {
                    // The connection is broken; the pool discards it, and the failure that matters is already thrown.
                }
            }
        } catch (SQLException e) {
            if (!committed) throw e;
            LOG.log(System.Logger.Level.WARNING, "Cannot close connection after successful commit", e);
        }
    }

    /** Only retry a failed commit when the server confirmed a rejection or rollback. */
    private static void commit(Connection connection) throws SQLException {
        try {
            connection.commit();
        } catch (SQLException e) {
            if (e instanceof SQLTransactionRollbackException || "40001".equals(e.getSQLState())
                    || SERVER_CANNOT_NOW.contains(e.getErrorCode())) throw e;
            throw new UnknownWriteResultException(e);
        }
    }

    /** Runs {@code sql} once for each row, as one JDBC batch. */
    static int[] executeBatch(Connection connection, String sql, List<Object[]> rows) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (Object[] row : rows) {
                for (int i = 0; i < row.length; i++) statement.setObject(i + 1, row[i]);
                statement.addBatch();
            }
            return statement.executeBatch();
        }
    }

    /** A column for each saved field; IllegalArgumentException when two have the same name. */
    static List<MysqlColumn> columns(EntityType type, JsonCodec jsonCodec, Function<EntityField, ColumnCodec> codecs) {
        Object newInstance = type.newInstance();
        Set<EntityField> keys = new HashSet<>(type.groupKeys());
        keys.addAll(type.mapKeys());
        if (type.id() != null) keys.add(type.id());
        List<MysqlColumn> columns = type.fields().stream()
                .map(field -> new MysqlColumn(field, keys.contains(field), newInstance, jsonCodec, codecs)).toList();
        Set<String> names = new HashSet<>();
        for (MysqlColumn column : columns)
            if (!names.add(column.name.toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException(type + " has two columns named " + column.name);
        return columns;
    }

    static String columnList(List<MysqlColumn> columns) {
        return columns.stream().map(MysqlColumn::quotedName).collect(Collectors.joining(", "));
    }

    static String insertSql(String table, List<MysqlColumn> columns) {
        return "INSERT INTO " + MysqlColumn.quote(table) + " (" + columnList(columns) + ") VALUES ("
                + String.join(", ", Collections.nCopies(columns.size(), "?")) + ")";
    }

    /** The column values of {@code entity}, in the columns' order. */
    static Object[] encodeRow(List<MysqlColumn> columns, Object entity) {
        Object[] row = new Object[columns.size()];
        for (int i = 0; i < row.length; i++) row[i] = columns.get(i).encode(entity);
        return row;
    }

    /**
     * Warns once of a MySQL URL without {@code rewriteBatchedStatements=true}: the driver then sends a batch a
     * statement at a time, which wrote a third as many rows a second.
     */
    static void warnUnlessBatchesAreRewritten(DataSource dataSource) {
        try (Connection connection = dataSource.getConnection()) {
            String url = connection.getMetaData().getURL();
            if (url != null && url.startsWith("jdbc:mysql:") && !url.contains("rewriteBatchedStatements=true"))
                LOG.log(System.Logger.Level.WARNING, "The JDBC URL has no rewriteBatchedStatements=true: batches go to MySQL a statement at a time");
        } catch (SQLException e) {
            LOG.log(System.Logger.Level.DEBUG, () -> "cannot read the JDBC URL: " + e);
        }
    }
}
