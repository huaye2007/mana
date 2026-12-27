package cn.managame.benchmark.mysql;

import cn.managame.data.DataOperation;
import cn.managame.data.annotation.Id;
import cn.managame.data.mysql.MysqlEntityMapper;
import cn.managame.data.mysql.MysqlLogWriter;
import cn.managame.data.mysql.annotation.PartitionKey;
import cn.managame.data.mysql.annotation.PartitionType;
import cn.managame.data.mysql.annotation.Table;
import cn.managame.data.spi.Change;
import cn.managame.data.spi.EntityType;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.h2.jdbcx.JdbcConnectionPool;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/** One default-sized batch per transaction through the backend, with H2 in MySQL mode. */
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class BatchBenchmark {
    private static final int ROWS = 500;

    @Table(name = "event_log")
    static class Event {
        @PartitionKey(type = PartitionType.DAY) long timeMs;
        long playerId;
    }

    @State(Scope.Thread)
    public static class DailyLogs {
        final List<Object> rows = new ArrayList<>(ROWS);
        final JdbcConnectionPool pool = database();
        final MysqlLogWriter writer = new MysqlLogWriter(pool);

        @Setup public void start() throws SQLException {
            try (Connection connection = pool.getConnection(); var sql = connection.createStatement()) {
                for (String name : List.of("event_log", "event_log_20261030"))
                    sql.execute("CREATE TABLE " + name + " (time_ms BIGINT DEFAULT 0, player_id BIGINT DEFAULT 0)");
            }
            writer.prepare(Event.class);
            long start = Instant.parse("2026-10-30T12:00:00Z").toEpochMilli();
            for (int i = 0; i < ROWS; i++) {
                var event = new Event();
                event.timeMs = start + i;
                event.playerId = i + 1;
                rows.add(event);
            }
        }

        @TearDown(Level.Invocation) public void clear() throws SQLException {
            try (Connection connection = pool.getConnection(); var sql = connection.createStatement()) {
                sql.execute("TRUNCATE TABLE event_log_20261030");
            }
        }

        @TearDown public void stop() { pool.dispose(); }
    }

    @Table(name = "region_log")
    static class RegionEvent {
        @PartitionKey long region;
        long playerId;
    }

    @State(Scope.Thread)
    public static class RegionLogs {
        final List<Object> rows = new ArrayList<>(ROWS);
        final JdbcConnectionPool pool = database();
        final MysqlLogWriter writer = new MysqlLogWriter(pool);

        @Setup public void start() throws SQLException {
            try (Connection connection = pool.getConnection(); var sql = connection.createStatement()) {
                for (String suffix : List.of("", "_1000", "_1001", "_1002", "_1003"))
                    sql.execute("CREATE TABLE region_log" + suffix + " (region BIGINT DEFAULT 0, player_id BIGINT DEFAULT 0)");
            }
            writer.prepare(RegionEvent.class);
            for (int i = 0; i < ROWS; i++) {
                var event = new RegionEvent();
                event.region = 1000 + i % 4;
                event.playerId = i + 1;
                rows.add(event);
            }
        }

        @TearDown(Level.Invocation) public void clear() throws SQLException {
            try (Connection connection = pool.getConnection(); var sql = connection.createStatement()) {
                for (int i = 1000; i < 1004; i++) sql.execute("TRUNCATE TABLE region_log_" + i);
            }
        }

        @TearDown public void stop() { pool.dispose(); }
    }

    @Table(name = "marker")
    static class Marker { @Id long id; }

    @State(Scope.Thread)
    public static class Markers {
        record Row(Long id, Marker entity) implements Change {}

        final List<Change> rows = new ArrayList<>(ROWS);
        final JdbcConnectionPool pool = database();
        final MysqlEntityMapper mapper = new MysqlEntityMapper(pool);
        final EntityType type = EntityType.of(Marker.class);

        @Setup public void start() throws SQLException {
            mapper.prepare(type);
            for (long i = 1; i <= ROWS; i++) {
                var marker = new Marker();
                marker.id = i;
                rows.add(new Row(i, marker));
            }
            mapper.write(type, DataOperation.INSERT, rows);
        }

        @TearDown public void stop() { pool.dispose(); }
    }

    private static JdbcConnectionPool database() {
        return JdbcConnectionPool.create("jdbc:h2:mem:batch" + Thread.currentThread().threadId()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE", "sa", "");
    }

    @Benchmark @OperationsPerInvocation(ROWS) public void dailyLogs(DailyLogs logs) throws SQLException {
        logs.writer.write(Event.class, logs.rows);
    }

    @Benchmark @OperationsPerInvocation(ROWS) public void valueLogs(RegionLogs logs) throws SQLException {
        logs.writer.write(RegionEvent.class, logs.rows);
    }

    @Benchmark public void singleKeyOnlyUpdate(Markers markers) throws SQLException {
        markers.mapper.write(markers.type, DataOperation.UPDATE, List.of(markers.rows.getFirst()));
    }

    @Benchmark @OperationsPerInvocation(ROWS) public void keyOnlyUpdate(Markers markers) throws SQLException {
        markers.mapper.write(markers.type, DataOperation.UPDATE, markers.rows);
    }
}
