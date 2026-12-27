package cn.managame.data.mysql;

import cn.managame.data.spi.EntityField;
import cn.managame.data.spi.EntityType;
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

    private Jdbc() {}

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
                } catch (SQLException | RuntimeException rollbackFailure) {
                    // Restoring auto-commit here could commit a partially written batch.
                    autoCommit = false;
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            } finally {
                try {
                    if (autoCommit) connection.setAutoCommit(true);
                } catch (SQLException | RuntimeException e) {
                    LOG.log(System.Logger.Level.WARNING, "Cannot restore auto-commit after transaction", e);
                }
            }
        } catch (SQLException | RuntimeException e) {
            if (!committed) throw e;
            LOG.log(System.Logger.Level.WARNING, "Cannot close connection after successful commit", e);
        }
    }

    /** Only an explicit rollback makes a failed commit safe to replay. */
    private static void commit(Connection connection) throws SQLException {
        try {
            connection.commit();
        } catch (SQLTransactionRollbackException rolledBack) {
            throw rolledBack;
        } catch (SQLException | RuntimeException e) {
            // A connection wrapper can fail after the server has already committed.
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
        List<MysqlColumn> columns = type.fields().stream()
                .map(field -> new MysqlColumn(type, field, jsonCodec, codecs)).toList();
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
