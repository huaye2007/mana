package cn.managame.data.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.DataException;
import cn.managame.data.GameData;
import cn.managame.data.LogRepository;
import cn.managame.data.annotation.Id;
import cn.managame.data.annotation.Repository;
import cn.managame.data.mysql.Fixtures.Database;
import cn.managame.data.mysql.Fixtures.ItemLog;
import cn.managame.data.mysql.Fixtures.ItemLogs;
import cn.managame.data.mysql.Fixtures.ReportedFailures;
import cn.managame.data.mysql.annotation.PartitionKey;
import cn.managame.data.mysql.annotation.PartitionType;
import cn.managame.data.mysql.annotation.Table;
import cn.managame.data.spi.UnknownWriteResultException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class MysqlLogWriterTest {
    private static final long OCT_30 = Instant.parse("2026-10-30T12:00:00Z").toEpochMilli();
    private static final long OCT_31 = Instant.parse("2026-10-31T15:00:00Z").toEpochMilli();
    private final Database database = Fixtures.database();
    private final ReportedFailures reported = new ReportedFailures();

    private GameData start(MysqlLogWriter writer) {
        return GameData.builder().logRepositories(writer, List.of(ItemLogs.class)).errorHandler(reported)
                .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofMinutes(2)).build();
    }

    @Test
    void requiresPrimitiveDefaultsOnTheLogBaseTable() {
        database.execute("ALTER TABLE item_log ALTER COLUMN delta DROP DEFAULT");
        var writer = new MysqlLogWriter(database);
        var error = assertThrows(DataException.class, () -> writer.prepare(ItemLog.class));
        assertTrue(error.getMessage().contains("item_log.delta"), error::getMessage);
    }

    @Table(name = "event_log")
    static class Event { @Id long id; }

    @Test
    void refusesAnUnsetIdOnALogWithAnExplicitPrimaryKey() {
        database.execute("CREATE TABLE event_log (id BIGINT DEFAULT 0 PRIMARY KEY)");
        var writer = new MysqlLogWriter(database);
        writer.prepare(Event.class);
        assertThrows(IllegalArgumentException.class, () -> writer.write(Event.class, List.of(new Event())));
        assertTrue(database.rows("SELECT id FROM event_log").isEmpty());
    }

    @Test
    void writesAnUnpartitionedBatchWithOneTransaction() {
        try (var data = GameData.builder().logRepositories(new MysqlLogWriter(database), List.of(Logins.class))
                .errorHandler(reported).flushInterval(Duration.ofMinutes(1)).build()) {
            var logs = data.repository(Logins.class);
            logs.insert(new Login(100));
            logs.insert(new Login(200));
            database.failAfterNextCommit = true;
            assertThrows(DataException.class, data::flushLogs);
            assertEquals(2, reported.all().size());
            assertInstanceOf(UnknownWriteResultException.class, reported.all().getFirst().cause());
            logs.insert(new Login(300));
            data.flushLogs();
        }
        assertEquals(List.of(List.of(100L), List.of(200L), List.of(300L)), database.rows("SELECT player_id FROM item_log ORDER BY player_id"));
    }

    @Table(name = "item_log")
    static class Login {
        long playerId;
        Login() {}
        Login(long playerId) { this.playerId = playerId; }
    }

    @Repository
    static class Logins extends LogRepository<Login> {}

    @Table(name = "item_log")
    static class UnsafeLog {
        List<Long> playerIds = new ArrayList<>();
    }

    @Repository
    static class UnsafeLogs extends LogRepository<UnsafeLog> {}

    @Test
    void aBadLogMappingFailsBeforeAnyEntityTableIsCreated() {
        database.execute("DROP TABLE item");
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(reported)
                .repositories(new MysqlEntityMapper(database), List.of(Fixtures.Items.class))
                .logRepositories(new MysqlLogWriter(database), List.of(UnsafeLogs.class)).build());
        assertTrue(database.rows("SELECT table_name FROM information_schema.tables WHERE table_name='item'").isEmpty());
    }

    @Test
    void rejectsUnsafeLogCollectionsBeforePreparingSql() {
        var error = assertThrows(IllegalArgumentException.class, () -> new MysqlLogWriter(database).prepare(UnsafeLog.class));
        assertTrue(error.getMessage().contains("UnsafeLog.playerIds"));
    }

    @Test
    void neverReplaysLogsWhenAConnectionHookFailsDuringOrAfterCommit() {
        try (var data = GameData.builder().logRepositories(new MysqlLogWriter(database), List.of(Logins.class))
                .errorHandler(reported).flushInterval(Duration.ofMinutes(1)).build()) {
            var logs = data.repository(Logins.class);
            int expected = 0;
            for (String method : List.of("commit", "setAutoCommit", "close")) {
                logs.insert(new Login(100));
                logs.insert(new Login(200));
                expected += 2;
                database.failAfter = method;
                if (method.equals("commit")) {
                    assertThrows(DataException.class, data::flushLogs);
                    var unknown = assertInstanceOf(UnknownWriteResultException.class, reported.all().getFirst().cause());
                    assertInstanceOf(IllegalStateException.class, unknown.getCause());
                } else data.flushLogs();
                assertEquals(2, reported.all().size());
                assertEquals(expected, database.rows("SELECT player_id FROM item_log").size(), method);
            }
        }
    }

    @Test
    void uncheckedRollbackFailureDoesNotMaskAnUncertainCommit() {
        database.failAfterNextCommit = true;
        database.failAfter = "rollback";
        var unknown = assertThrows(UnknownWriteResultException.class, () -> Jdbc.inTransaction(database, connection -> {}));
        assertInstanceOf(IllegalStateException.class, unknown.getSuppressed()[0]);
    }

    @Test
    void checksTheExactPartitionNameOnceBeforeWriting() throws Exception {
        database.execute("CREATE TABLE itemXlogX20261101 (id BIGINT)");
        try (var connection = database.getConnection()) {
            assertTrue(MysqlSchema.tableExists(connection, "item_log_20261030"));
            assertFalse(MysqlSchema.tableExists(connection, "item_log_20261101"));
        }
        var writer = new MysqlLogWriter(database);
        writer.prepare(ItemLog.class);
        int before = database.tableReads.get();
        writer.write(ItemLog.class, List.of(new ItemLog(100, 1, 1, OCT_30)));
        writer.write(ItemLog.class, List.of(new ItemLog(100, 1, 2, OCT_30)));
        assertEquals(before + 1, database.tableReads.get());
        assertEquals(2, database.rows("SELECT * FROM item_log_20261030").size());
    }

    @Test
    void insertsLogsIntoTheirDaysTablesInOneBatch() {
        try (GameData data = start(new MysqlLogWriter(database))) {
            ItemLogs logs = data.repository(ItemLogs.class);
            logs.insert(new ItemLog(100, 5001, 1, OCT_30));
            logs.insert(new ItemLog(100, 5001, -1, OCT_31));
            logs.insert(new ItemLog(200, 5002, 3, OCT_31));
            data.flushLogs();
        }
        assertEquals(List.of(List.of(100L, 5001, 1, OCT_30)), database.rows("SELECT * FROM item_log_20261030"));
        assertEquals(2, database.rows("SELECT * FROM item_log_20261031").size());
        assertEquals(List.of(), database.rows("SELECT * FROM item_log"));
    }

    @Test
    void cutsDaysInThePartitionZone() {
        long lateOnOct30InUtc = Instant.parse("2026-10-30T20:00:00Z").toEpochMilli();   // Oct 31 in Shanghai
        try (GameData data = start(new MysqlLogWriter(database, null, ZoneId.of("Asia/Shanghai")))) {
            data.repository(ItemLogs.class).insert(new ItemLog(100, 5001, 1, lateOnOct30InUtc));
            data.flushLogs();
        }
        assertEquals(1, database.rows("SELECT * FROM item_log_20261031").size());
    }

    @Test
    void reusesLocalDaysAcrossDaylightSavingChangesAndOutOfOrderRows() throws Exception {
        var writer = new MysqlLogWriter(database, null, ZoneId.of("America/New_York"));
        writer.prepare(ItemLog.class);
        for (String suffix : List.of("20260308", "20260309", "20261101", "20261102"))
            database.execute("CREATE TABLE item_log_" + suffix + " AS SELECT * FROM item_log WHERE 1 = 0");

        long spring = Instant.parse("2026-03-09T04:00:00Z").toEpochMilli();
        long fall = Instant.parse("2026-11-02T05:00:00Z").toEpochMilli();
        writer.write(ItemLog.class, List.of(
                new ItemLog(1, 1, 1, spring - Duration.ofHours(23).toMillis()),
                new ItemLog(2, 1, 1, spring),
                new ItemLog(3, 1, 1, spring - 1),
                new ItemLog(4, 1, 1, fall - Duration.ofHours(25).toMillis()),
                new ItemLog(5, 1, 1, fall - 1),
                new ItemLog(6, 1, 1, fall)));
        assertEquals(List.of(List.of(1L), List.of(3L)), database.rows("SELECT player_id FROM item_log_20260308 ORDER BY player_id"));
        assertEquals(List.of(List.of(2L)), database.rows("SELECT player_id FROM item_log_20260309"));
        assertEquals(List.of(List.of(4L), List.of(5L)), database.rows("SELECT player_id FROM item_log_20261101 ORDER BY player_id"));
        assertEquals(List.of(List.of(6L)), database.rows("SELECT player_id FROM item_log_20261102"));
    }

    @Table(name = "period_log")
    static class Monthly {
        @PartitionKey(type = PartitionType.MONTH) long createdAt;
        Monthly() {}
        Monthly(long time) { createdAt = time; }
    }

    @Table(name = "period_log")
    static class Yearly {
        @PartitionKey(type = PartitionType.YEAR) long createdAt;
        Yearly() {}
        Yearly(long time) { createdAt = time; }
    }

    @Test
    void cutsMonthsAndYearsAtLocalMidnightInBothDirections() throws Exception {
        for (String suffix : List.of("", "_202612", "_202701", "_2026", "_2027"))
            database.execute("CREATE TABLE period_log" + suffix + " (created_at BIGINT DEFAULT 0)");
        var writer = new MysqlLogWriter(database, null, ZoneId.of("Asia/Shanghai"));
        writer.prepare(Monthly.class);
        writer.prepare(Yearly.class);
        long midnight = Instant.parse("2026-12-31T16:00:00Z").toEpochMilli();
        writer.write(Monthly.class, List.of(new Monthly(midnight), new Monthly(midnight - 1), new Monthly(midnight + 1)));
        writer.write(Yearly.class, List.of(new Yearly(midnight), new Yearly(midnight - 1), new Yearly(midnight + 1)));
        for (String suffix : List.of("2026", "202612"))
            assertEquals(List.of(List.of(midnight - 1)), database.rows("SELECT created_at FROM period_log_" + suffix));
        for (String suffix : List.of("2027", "202701"))
            assertEquals(List.of(List.of(midnight), List.of(midnight + 1)),
                    database.rows("SELECT created_at FROM period_log_" + suffix + " ORDER BY created_at"));
    }

    @Test
    void clocksCanMoveBackIntoThePreviousMonth() throws Exception {
        for (String suffix : List.of("", "_200910", "_200911"))
            database.execute("CREATE TABLE period_log" + suffix + " (created_at BIGINT DEFAULT 0)");
        var writer = new MysqlLogWriter(database, null, ZoneId.of("America/St_Johns"));
        writer.prepare(Monthly.class);
        // At 00:01 on November 1 the clock returned to 23:01 on October 31.
        long transition = Instant.parse("2009-11-01T02:31:00Z").toEpochMilli();
        writer.write(Monthly.class, List.of(new Monthly(transition - 1), new Monthly(transition)));
        assertEquals(List.of(List.of(transition - 1)), database.rows("SELECT created_at FROM period_log_200911"));
        assertEquals(List.of(List.of(transition)), database.rows("SELECT created_at FROM period_log_200910"));
    }

    @Table(name = "region_log")
    static class Region {
        @PartitionKey String region;
        Region() {}
        Region(String region) { this.region = region; }
    }

    @Test
    void valuePartitionsStillUseEachRowsValidatedKey() throws Exception {
        for (String suffix : List.of("", "_a", "_b"))
            database.execute("CREATE TABLE region_log" + suffix + " (region VARCHAR(16))");
        var writer = new MysqlLogWriter(database);
        writer.prepare(Region.class);
        writer.write(Region.class, List.of(new Region("a"), new Region("b"), new Region("a")));
        assertThrows(IllegalArgumentException.class, () -> writer.write(Region.class, List.of(new Region("b"), new Region("b!"))));
        assertEquals(List.of(List.of("a"), List.of("a")), database.rows("SELECT region FROM region_log_a"));
        assertEquals(List.of(List.of("b")), database.rows("SELECT region FROM region_log_b"));
    }

    @Table(name = "area_log")
    static class Area {
        @PartitionKey long area;
        long sequence;
        Area() {}
        Area(long area, long sequence) { this.area = area; this.sequence = sequence; }
    }

    @Test
    void groupsInterleavedNumericValuesAndKeepsTheOrderInEachTable() throws Exception {
        for (String suffix : List.of("", "_1000", "_2000"))
            database.execute("CREATE TABLE area_log" + suffix
                    + " (row_id BIGINT AUTO_INCREMENT PRIMARY KEY, area BIGINT DEFAULT 0, `sequence` BIGINT DEFAULT 0)");
        var writer = new MysqlLogWriter(database);
        writer.prepare(Area.class);
        writer.write(Area.class, List.of(new Area(1000, 3), new Area(2000, 2), new Area(1000, 1)));
        assertEquals(List.of(List.of(3L), List.of(1L)), database.rows("SELECT `sequence` FROM area_log_1000 ORDER BY row_id"));
        assertEquals(List.of(List.of(2L)), database.rows("SELECT `sequence` FROM area_log_2000"));
    }

    @Test
    void validatesAllSuffixesAndTheCompleteNameBeforePreparingAnyPartition() throws Exception {
        var writer = new MysqlLogWriter(database);
        String longest = "a".repeat(64 - "region_log_".length());
        for (String suffix : List.of("", "_" + longest))
            database.execute("CREATE TABLE region_log" + suffix + " (region VARCHAR(64))");
        writer.prepare(Region.class);
        int reads = database.tableReads.get();
        for (String invalid : List.of(longest + "a", "a$b", "bad!", "a.b"))
            assertThrows(IllegalArgumentException.class, () -> writer.write(Region.class, List.of(new Region("new"), new Region(invalid))));
        assertEquals(reads, database.tableReads.get());
        writer.write(Region.class, List.of(new Region(longest)));
        assertEquals(List.of(List.of(longest)), database.rows("SELECT region FROM region_log_" + longest));
    }

    @Test
    void dropsALogWithoutATableAndWritesTheOthers() {
        long noTableYet = Instant.parse("2026-11-01T00:00:00Z").toEpochMilli();   // H2 cannot create it LIKE the base table
        try (GameData data = start(new MysqlLogWriter(database))) {
            ItemLogs logs = data.repository(ItemLogs.class);
            logs.insert(new ItemLog(100, 5001, 1, OCT_30));
            logs.insert(new ItemLog(100, 5001, 2, noTableYet));
            assertThrows(DataException.class, data::flushLogs);
        }
        assertEquals(1, database.rows("SELECT * FROM item_log_20261030").size());
        assertEquals(1, reported.all().size());
    }

    @Test
    void retriesLogsWhenNoConnectionWasAcquired() {
        try (GameData data = start(new MysqlLogWriter(database))) {
            data.repository(ItemLogs.class).insert(new ItemLog(100, 5001, 1, OCT_30));
            database.refuseNextConnection = true;
            data.flushLogs();
            assertEquals(1, data.stats().logs().getFirst().failures());
        }
        assertEquals(1, database.rows("SELECT * FROM item_log_20261030").size());
        assertEquals(List.of(), reported.all());
    }

    @Test
    void lostCommitReplyDoesNotDuplicateLogs() {
        try (GameData data = start(new MysqlLogWriter(database))) {
            ItemLogs logs = data.repository(ItemLogs.class);
            logs.insert(new ItemLog(100, 5001, 1, OCT_30));
            logs.insert(new ItemLog(200, 5001, 2, OCT_30));
            database.failAfterNextCommit = true;
            assertThrows(DataException.class, data::flushLogs);
            data.flushLogs();
        }
        assertEquals(2, database.rows("SELECT * FROM item_log_20261030").size());
        assertEquals(2, reported.all().size());
        assertInstanceOf(UnknownWriteResultException.class, reported.all().getFirst().cause());
    }

    @Test
    void aCloseFailureAfterCommitDoesNotReplayLogs() {
        try (GameData data = start(new MysqlLogWriter(database))) {
            var logs = data.repository(ItemLogs.class);
            logs.insert(new ItemLog(100, 5001, 1, OCT_30));
            data.flushLogs(); // Prepare the partition before failing the transaction's close.
            logs.insert(new ItemLog(100, 5001, 2, OCT_30));
            database.failAfterNextClose = true;
            data.flushLogs();
            assertEquals(0, data.stats().logs().getFirst().failures());
        }
        assertEquals(2, database.rows("SELECT * FROM item_log_20261030").size());
        assertEquals(List.of(), reported.all());
    }
}
