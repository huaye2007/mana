package cn.managame.data.mysql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.DataException;
import cn.managame.data.GameData;
import cn.managame.data.GroupKeys;
import cn.managame.data.GroupRepository;
import cn.managame.data.LogRepository;
import cn.managame.data.SingleRepository;
import cn.managame.data.annotation.GroupKey;
import cn.managame.data.annotation.Id;
import cn.managame.data.annotation.MapKey;
import cn.managame.data.annotation.Repository;
import cn.managame.data.mysql.annotation.Column;
import cn.managame.data.mysql.annotation.PartitionKey;
import cn.managame.data.mysql.annotation.PartitionType;
import cn.managame.data.mysql.annotation.Table;
import cn.managame.data.spi.EntityType;
import com.mysql.cj.jdbc.MysqlDataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Against a real MySQL, skipped unless its address is given. Use a database that can be thrown away: the test creates
 * and drops tables named {@code managame_it_*}, and refuses to run when they exist.
 *
 * <pre>
 * MANAGAME_DATA_MYSQL_URL=jdbc:mysql://127.0.0.1:3306/scratch?rewriteBatchedStatements=true
 * MANAGAME_DATA_MYSQL_USER=... MANAGAME_DATA_MYSQL_PASSWORD=...
 * </pre>
 */
@EnabledIfEnvironmentVariable(named = "MANAGAME_DATA_MYSQL_URL", matches = ".+")
class MysqlIntegrationTest {
    @Table(name = "managame_it_player")
    static class Player {
        @Id long id;
        String name;
        int level;
        Map<Integer, Long> items = new ConcurrentHashMap<>();

        Player() {}

        Player(long id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    @Table(name = "managame_it_item")
    static class Item {
        @Id long uid;
        @GroupKey long playerId;
        @MapKey int slot;
        int amount;

        Item() {}

        Item(long uid, long playerId, int slot, int amount) {
            this.uid = uid;
            this.playerId = playerId;
            this.slot = slot;
            this.amount = amount;
        }
    }

    @Table(name = "managame_it_log")
    static class Log {
        long playerId;
        @PartitionKey(type = PartitionType.DAY) long createdAt;

        Log() {}

        Log(long playerId, long createdAt) {
            this.playerId = playerId;
            this.createdAt = createdAt;
        }
    }

    @Repository
    static final class Players extends SingleRepository<Long, Player> {}

    @Repository
    static final class Items extends GroupRepository<Integer, Item> {}

    @Repository
    static final class Logs extends LogRepository<Log> {}

    @Table(name = "managame_it_string")
    static class NamedItem {
        @Id @Column(type = "VARCHAR(48)") String uid;
        @GroupKey String owner;
        @MapKey int slot;
        @Column(type = "VARCHAR(4)") String label;

        NamedItem() {}

        NamedItem(String uid, String owner, int slot, String label) {
            this.uid = uid;
            this.owner = owner;
            this.slot = slot;
            this.label = label;
        }
    }

    @Repository
    static final class NamedItems extends GroupRepository<Integer, NamedItem> {}

    private static GameData namedItems(MysqlEntityMapper mapper, Fixtures.ReportedFailures failures) {
        return GameData.builder().repositories(mapper, List.of(NamedItems.class)).errorHandler(failures)
                .batchSize(2).flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofNanos(1)).build();
    }

    @Test
    void isolatesStringKeysAndRejectsOnlyTheInvalidReplacement() throws SQLException {
        MysqlDataSource source = scratchDatabase();
        Fixtures.ReportedFailures failures = new Fixtures.ReportedFailures();
        List<String> names = List.of("Alice", "alice", "Álice", "Alice ");
        try (GameData data = namedItems(new MysqlEntityMapper(source), failures)) {
            NamedItems items = data.repository(NamedItems.class);
            for (String owner : names) items.insert(new NamedItem(owner, owner, 1, "ok"));
            for (int slot = 1; slot <= 6; slot++) items.insert(new NamedItem("b" + slot, "Bob", slot, "old"));
            data.flush();
            for (String owner : names) assertEquals(owner, items.get(GroupKeys.of(owner), 1).uid);
            items.update(GroupKeys.of("alice"), 1, item -> item.label = "new");
            data.flush();
            assertEquals(1, count(source, "SELECT COUNT(*) FROM managame_it_string WHERE label = 'new' AND uid = 'alice'"));
            assertEquals(3, count(source, "SELECT COUNT(*) FROM managame_it_string WHERE label = 'ok'"));

            GroupKeys bob = GroupKeys.of("Bob");
            for (int slot = 1; slot <= 6; slot++) {
                items.delete(items.get(bob, slot));
                items.insert(new NamedItem("b" + slot, "Bob", slot, slot == 4 ? "too-long" : "new"));
            }
            assertThrows(DataException.class, data::flush);
            assertEquals(1, failures.all().size());
            assertEquals("b4", ((NamedItem) failures.all().getFirst().value()).uid);
            for (int slot = 1; slot <= 6; slot++) assertEquals(slot == 4 ? "old" : "new", items.get(bob, slot).label);
        } finally {
            execute(source, "DROP TABLE IF EXISTS managame_it_string");
        }
    }

    @Test
    void refusesMissingIdsAndInexactStringKeysOnExistingTables() throws SQLException {
        MysqlDataSource source = scratchDatabase();
        try {
            execute(source, "CREATE TABLE managame_it_string (owner VARCHAR(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci,"
                    + " slot INT DEFAULT 0, label VARCHAR(4), PRIMARY KEY(owner, slot))");
            execute(source, "INSERT INTO managame_it_string VALUES ('Alice',1,'a'), ('Bob',1,'b')");
            Fixtures.ReportedFailures failures = new Fixtures.ReportedFailures();
            assertThrows(DataException.class, () -> namedItems(new MysqlEntityMapper(source), failures));
            assertEquals(0, count(source, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()"
                    + " AND table_name = 'managame_it_string' AND column_name = 'uid'"));
            execute(source, "ALTER TABLE managame_it_string ADD uid VARCHAR(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin");
            execute(source, "UPDATE managame_it_string SET uid = owner");
            execute(source, "ALTER TABLE managame_it_string ADD UNIQUE KEY uid_only (uid)");
            MysqlEntityMapper checks = MysqlEntityMapper.builder(source).createMissing(false).build();
            assertThrows(DataException.class, () -> namedItems(checks, failures));
            execute(source, "ALTER TABLE managame_it_string MODIFY owner VARCHAR(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL");
            var nullable = assertThrows(DataException.class, () -> namedItems(checks, failures));
            assertTrue(nullable.getMessage().contains("NOT NULL"));
            execute(source, "ALTER TABLE managame_it_string MODIFY uid VARCHAR(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_bin NOT NULL");
            namedItems(checks, failures).close();
            execute(source, "ALTER TABLE managame_it_string DROP INDEX uid_only, ADD UNIQUE KEY uid_prefix (uid(1))");
            assertThrows(DataException.class, () -> namedItems(checks, failures));
            execute(source, "ALTER TABLE managame_it_string ADD UNIQUE KEY uid_only (uid)");
            execute(source, "ALTER TABLE managame_it_string MODIFY uid VARCHAR(48) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL");
            assertThrows(DataException.class, () -> namedItems(checks, failures));
        } finally {
            execute(source, "DROP TABLE IF EXISTS managame_it_string");
        }
    }

    @Test
    void keyColumnsMustCoverTheJavaRange() throws SQLException {
        var source = scratchDatabase();
        for (String slot : List.of("INT UNSIGNED", "MEDIUMINT", "SMALLINT")) {
            execute(source, "CREATE TABLE managame_it_item (uid BIGINT DEFAULT 0 PRIMARY KEY, player_id BIGINT NOT NULL DEFAULT 0,"
                    + " slot " + slot + " NOT NULL DEFAULT 0, amount INT NOT NULL DEFAULT 0)");
            try {
                var error = assertThrows(DataException.class, () -> GameData.builder().errorHandler(new Fixtures.ReportedFailures())
                        .repositories(new MysqlEntityMapper(source), List.of(Items.class)).build().close());
                assertTrue(error.getMessage().contains("managame_it_item.slot"), error::getMessage);
            } finally {
                execute(source, "DROP TABLE managame_it_item");
            }
        }
    }

    @Table(name = "managame_it_text")
    static class TextRow {
        @Id long id;
        @Column(type = "VARCHAR(1024)") String name;
        @Column(type = "TEXT", defaultValue = "'ignored'") String bio;
        @Column(type = "MEDIUMTEXT") String story;
        @Column(type = "LONGTEXT") String details;
        @Column(type = "VARCHAR(120)") String shorter;
        @Column(type = "TEXT") String indexed;
        @Column(type = "TEXT") String tag;
        @Column(type = "TEXT") String computed;
        String implicit;
    }

    @Table(name = "managame_it_text")
    static class LongerBio {
        @Id long id;
        @Column(type = "MEDIUMTEXT") String bio;
    }

    @Test
    void widensTextOnceAndKeepsExistingDataAndColumnAttributes() throws SQLException {
        var source = scratchDatabase();
        String columns = "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE() AND table_name = 'managame_it_text' AND ";
        execute(source, "CREATE TABLE managame_it_text (id BIGINT DEFAULT 0 PRIMARY KEY, name VARCHAR(64) DEFAULT 'a\\\\b',"
                + " bio VARCHAR(32) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL DEFAULT 'it''s me' COMMENT 'user''s bio',"
                + " story TEXT, details MEDIUMTEXT, shorter TEXT, indexed VARCHAR(20), tag VARCHAR(16), implicit VARCHAR(9),"
                + " computed VARCHAR(16) GENERATED ALWAYS AS (LEFT(implicit, 5)) VIRTUAL,"
                + " UNIQUE KEY by_tag (tag(5)), KEY by_name (id, indexed)) DEFAULT CHARSET=latin1");
        try {
            execute(source, "INSERT INTO managame_it_text (id, name, bio, shorter) VALUES (1,'old','你好',REPEAT('x',4000))");
            EntityType type = EntityType.of(TextRow.class);
            MysqlEntityMapper.builder(source).createMissing(false).build().prepare(type);
            assertEquals(1, count(source, columns + "column_name = 'bio' AND column_type = 'varchar(32)'"));
            new MysqlEntityMapper(source).prepare(type);
            assertEquals(1, count(source, columns + "column_name = 'name' AND column_type = 'varchar(1024)' AND is_nullable = 'YES'"));
            assertEquals(1, count(source, columns + "column_name = 'bio' AND data_type = 'text' AND is_nullable = 'NO'"
                    + " AND collation_name = 'utf8mb4_bin' AND column_comment = 'user''s bio'"));
            assertEquals(1, count(source, columns + "column_name = 'story' AND data_type = 'mediumtext'"));
            assertEquals(1, count(source, columns + "column_name = 'details' AND data_type = 'longtext'"));
            assertEquals(1, count(source, columns + "column_name = 'indexed' AND column_type = 'varchar(20)'"));
            assertEquals(1, count(source, columns + "column_name = 'tag' AND column_type = 'varchar(16)'"));
            assertEquals(1, count(source, columns + "column_name = 'computed' AND column_type = 'varchar(16)' AND extra = 'VIRTUAL GENERATED'"));
            assertEquals(1, count(source, columns + "column_name = 'implicit' AND column_type = 'varchar(9)'"));
            execute(source, "INSERT INTO managame_it_text (id, name, story) VALUES (2, REPEAT('a',1024), REPEAT('b',70000))");
            new MysqlEntityMapper(source).prepare(EntityType.of(LongerBio.class));
            new MysqlEntityMapper(source).prepare(type);
            execute(source, "INSERT INTO managame_it_text (id) VALUES (3)");
            assertEquals(1, count(source, columns + "column_name = 'bio' AND data_type = 'mediumtext'"));
            assertEquals(1, count(source, "SELECT COUNT(*) FROM managame_it_text WHERE id = 3 AND HEX(name) = '615C62'"));
            assertEquals(2, count(source, "SELECT COUNT(*) FROM managame_it_text WHERE bio = 'it''s me'"));
            assertEquals(1, count(source, "SELECT COUNT(*) FROM managame_it_text WHERE name = 'old' AND bio = '你好' AND LENGTH(shorter) = 4000"));
        } finally {
            execute(source, "DROP TABLE managame_it_text");
        }
    }

    @Test
    void conflictingInsertCannotTurnIntoAnUpdateOrDelete() throws SQLException {
        var source = scratchDatabase();
        try (var data = GameData.builder().errorHandler(new Fixtures.ReportedFailures())
                .repositories(new MysqlEntityMapper(source, new Fixtures.Json()), List.of(Players.class))
                .flushInterval(Duration.ofHours(1)).build()) {
            execute(source, "INSERT INTO managame_it_player (id, name) VALUES (7, 'original')");
            var players = data.repository(Players.class);
            players.insert(new Player(7, "duplicate"));
            players.insert(new Player(8, "ok"));
            assertThrows(DataException.class, data::flush);
            assertThrows(IllegalStateException.class, () -> players.update(7L, p -> p.name = "bad"));
            assertThrows(IllegalStateException.class, () -> players.delete(7L));
            players.update(8L, p -> p.level++);
            data.flush();
            assertEquals(2, count(source, "SELECT COUNT(*) FROM managame_it_player WHERE (id=7 AND name='original') OR (id=8 AND level=1)"));
        } finally {
            execute(source, "DROP TABLE IF EXISTS managame_it_player");
        }
    }

    @Test
    void writesToMysql() throws SQLException {
        MysqlDataSource source = scratchDatabase();
        execute(source, "CREATE TABLE managame_it_player (id BIGINT DEFAULT 0 PRIMARY KEY, name VARCHAR(16), level INT NOT NULL DEFAULT 0, items JSON)");
        execute(source, "CREATE TABLE managame_it_item (uid BIGINT DEFAULT 0 PRIMARY KEY, player_id BIGINT NOT NULL DEFAULT 0, slot INT NOT NULL DEFAULT 0,"
                + " amount INT NOT NULL DEFAULT 0, UNIQUE KEY (player_id, slot))");
        execute(source, "CREATE TABLE managame_it_log (player_id BIGINT DEFAULT 0, created_at BIGINT DEFAULT 0)");
        long day = Instant.parse("2026-10-31T08:00:00Z").toEpochMilli();
        try (GameData data = GameData.builder().errorHandler(new Fixtures.ReportedFailures())
                .repositories(new MysqlEntityMapper(source, new Fixtures.Json()), List.of(Players.class, Items.class))
                .logRepositories(new MysqlLogWriter(source), List.of(Logs.class))
                .flushInterval(Duration.ofMinutes(1)).build()) {
            Players players = data.repository(Players.class);
            Items items = data.repository(Items.class);
            for (long id = 1; id <= 250; id++) players.insert(new Player(id, "p" + id));
            data.flush();
            for (long id = 1; id <= 250; id++) players.update(id, player -> player.level = (int) player.id * 2);
            players.get(3L).items.put(5001, 9L);
            players.update(players.get(3L));
            players.delete(250L);
            items.insert(new Item(1, 1, 0, 1));
            items.insert(new Item(2, 1, 1, 1));
            data.flush();
            items.delete(items.get(GroupKeys.of(1L), 0));
            items.insert(new Item(3, 1, 0, 7));
            data.repository(Logs.class).insert(new Log(1, day));
            data.flush();
            data.flushLogs();

            try (GameData reader = GameData.builder().errorHandler(new Fixtures.ReportedFailures())
                    .repositories(new MysqlEntityMapper(source, new Fixtures.Json()), List.of(Players.class, Items.class)).build()) {
                Players stored = reader.repository(Players.class);
                assertEquals(Map.of(5001, 9L), stored.get(3L).items);
                assertNull(stored.get(250L));
                assertEquals(7, reader.repository(Items.class).get(GroupKeys.of(1L), 0).amount);
            }
            assertEquals(498L, count(source, "SELECT level FROM managame_it_player WHERE id = 249"));
            assertEquals(1L, count(source, "SELECT COUNT(*) FROM managame_it_log_20261031"));
        } finally {
            for (String table : List.of("managame_it_player", "managame_it_item", "managame_it_log", "managame_it_log_20261031"))
                execute(source, "DROP TABLE IF EXISTS " + table);
        }
    }

    @Table(name = "managame_it_made")
    static class Made {
        @Id long id;
        String name;
        int level = 1;
        boolean active = true;
        Map<Integer, Long> items = new ConcurrentHashMap<>();
        byte[] avatar;

        Made() {}
    }

    @Table(name = "managame_it_made_item")
    static class MadeItem {
        @Id long uid;
        @GroupKey long playerId;
        @MapKey int slot;

        MadeItem() {}

        MadeItem(long uid, long playerId, int slot) {
            this.uid = uid;
            this.playerId = playerId;
            this.slot = slot;
        }
    }

    @Repository
    static final class Mades extends SingleRepository<Long, Made> {}

    @Repository
    static final class MadeItems extends GroupRepository<Integer, MadeItem> {}

    @Test
    void refusesMissingPrimaryKeyDefaultsBeforeAddingColumns() throws SQLException {
        MysqlDataSource source = scratchDatabase();
        try {
            execute(source, "CREATE TABLE managame_it_made (id BIGINT PRIMARY KEY, name VARCHAR(32))");
            for (boolean create : List.of(true, false)) {
                var mapper = MysqlEntityMapper.builder(source).json(new Fixtures.Json()).createMissing(create).build();
                var failure = assertThrows(DataException.class, () -> GameData.builder().errorHandler(new Fixtures.ReportedFailures())
                        .repositories(mapper, List.of(Mades.class)).build().close());
                if (create) assertTrue(failure.getMessage().contains("managame_it_made.id"), failure::getMessage);
            }
            assertEquals(2, count(source, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()"
                    + " AND table_name = 'managame_it_made'"));
        } finally {
            execute(source, "DROP TABLE IF EXISTS managame_it_made");
        }
    }

    @Test
    void refusesAnIntegerIdMappedToTwoDistinctTextKeys() throws SQLException {
        MysqlDataSource source = scratchDatabase();
        try {
            execute(source, "CREATE TABLE managame_it_made_item (uid VARCHAR(32) PRIMARY KEY, player_id BIGINT, slot INT)");
            execute(source, "INSERT INTO managame_it_made_item VALUES ('1', 1, 1), ('01', 1, 2)");
            DataException failure = assertThrows(DataException.class, () -> GameData.builder().errorHandler(new Fixtures.ReportedFailures())
                    .repositories(new MysqlEntityMapper(source), List.of(MadeItems.class)).build());
            assertTrue(failure.getMessage().contains("managame_it_made_item.uid"));
            assertEquals(2, count(source, "SELECT COUNT(*) FROM managame_it_made_item"));
        } finally {
            execute(source, "DROP TABLE IF EXISTS managame_it_made_item");
        }
    }

    /** What the mapper creates, on MySQL itself: columns added to a table, a table with its group index, and nothing twice. */
    @Test
    void createsWhatTheTablesLack() throws SQLException {
        MysqlDataSource source = scratchDatabase();
        try {
            execute(source, "CREATE TABLE managame_it_made (id BIGINT DEFAULT 0 PRIMARY KEY, name VARCHAR(32))");
            execute(source, "INSERT INTO managame_it_made VALUES (7, 'old')");
            try (GameData data = GameData.builder().errorHandler(new Fixtures.ReportedFailures())
                    .repositories(new MysqlEntityMapper(source, new Fixtures.Json()), List.of(Mades.class, MadeItems.class))
                    .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofNanos(1)).build()) {
                Made stored = data.repository(Mades.class).get(7L);
                assertEquals("old", stored.name);
                assertEquals(1, stored.level, "the column added for it defaults to what the constructor gives the field");
                assertTrue(stored.active);
                assertEquals(Map.of(), stored.items, "NULL in the row: as the constructor made it");
                MadeItems items = data.repository(MadeItems.class);
                items.insert(new MadeItem(1, 100, 0));
                items.insert(new MadeItem(2, 100, 1));
                data.flush();
                assertEquals(2, items.getGroup(GroupKeys.of(100L)).size());
            }
            execute(source, "INSERT INTO managame_it_made_item (uid, player_id, slot) VALUES (3, 100, 0)");
            GameData.builder().errorHandler(new Fixtures.ReportedFailures())
                    .repositories(new MysqlEntityMapper(source, new Fixtures.Json()), List.of(Mades.class, MadeItems.class)).build().close();
            assertEquals(3L, count(source, "SELECT COUNT(*) FROM managame_it_made_item"), "built again over what is there");
            String indexes = "SELECT COUNT(*) FROM information_schema.statistics WHERE table_schema = DATABASE()"
                    + " AND table_name = 'managame_it_made_item' AND index_name <> 'PRIMARY'";
            assertEquals(1, count(source, indexes));
            assertEquals(1, count(source, indexes + " AND column_name = 'player_id' AND non_unique = 1"));
            assertEquals(3, count(source, "SELECT COUNT(*) FROM information_schema.columns WHERE table_schema = DATABASE()"
                    + " AND table_name = 'managame_it_made_item' AND is_nullable = 'NO' AND column_default = '0'"));
            execute(source, "ALTER TABLE managame_it_made_item ALTER COLUMN slot DROP DEFAULT");
            var checks = MysqlEntityMapper.builder(source).createMissing(false).build();
            var missing = assertThrows(DataException.class, () -> GameData.builder().errorHandler(new Fixtures.ReportedFailures())
                    .repositories(checks, List.of(MadeItems.class)).build().close());
            assertTrue(missing.getMessage().contains("managame_it_made_item.slot"), missing::getMessage);
        } finally {
            for (String table : List.of("managame_it_made", "managame_it_made_item")) execute(source, "DROP TABLE IF EXISTS " + table);
        }
    }

    /** The database named by the environment, refused when it holds tables this test would take for its own. */
    private static MysqlDataSource scratchDatabase() throws SQLException {
        MysqlDataSource source = new MysqlDataSource();
        source.setURL(System.getenv("MANAGAME_DATA_MYSQL_URL"));
        source.setUser(System.getenv("MANAGAME_DATA_MYSQL_USER"));
        source.setPassword(System.getenv("MANAGAME_DATA_MYSQL_PASSWORD"));
        try (Connection connection = source.getConnection(); ResultSet tables = connection.getMetaData()
                .getTables(connection.getCatalog(), null, "managame_it_%", null)) {
            if (tables.next()) throw new IllegalStateException("managame_it_* tables exist; use a database that can be thrown away");
        }
        return source;
    }

    private static void execute(MysqlDataSource source, String sql) throws SQLException {
        try (Connection connection = source.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static long count(MysqlDataSource source, String sql) throws SQLException {
        try (Connection connection = source.getConnection(); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }

    @Test
    void neverUpdatesTheOwnerOfAnotherUniqueKey() throws SQLException {
        MysqlDataSource source = scratchDatabase();
        execute(source, "CREATE TABLE managame_it_player (id BIGINT DEFAULT 0 PRIMARY KEY, name VARCHAR(16) UNIQUE, level INT NOT NULL DEFAULT 0, items JSON)");
        try (GameData data = GameData.builder().errorHandler(new Fixtures.ReportedFailures())
                .repositories(new MysqlEntityMapper(source, new Fixtures.Json()), List.of(Players.class))
                .flushInterval(Duration.ofMinutes(1)).build()) {
            Players players = data.repository(Players.class);
            players.insert(new Player(1, "ann"));
            for (long id = 2; id < 10; id++) players.insert(new Player(id, "p" + id));
            data.flush();
            Player other = new Player(2, "ann");
            other.level = 10;
            players.update(other);
            for (long id = 3; id < 10; id++) players.update(new Player(id, "p" + id));
            assertThrows(DataException.class, data::flush);
            assertEquals(0, count(source, "SELECT level FROM managame_it_player WHERE id = 1"));
            assertEquals(9, count(source, "SELECT COUNT(*) FROM managame_it_player"));
        } finally {
            execute(source, "DROP TABLE IF EXISTS managame_it_player");
        }
    }

    @Test
    void updatesLargeAdjacentIdsAndDetectsMissingRowsInJdbcBatches() throws SQLException {
        MysqlDataSource source = scratchDatabase();
        long base = 1L << 58;
        var failures = new Fixtures.ReportedFailures();
        try (GameData data = GameData.builder().repositories(new MysqlEntityMapper(source), List.of(Items.class))
                .errorHandler(failures).flushInterval(Duration.ofMinutes(1)).build()) {
            Items items = data.repository(Items.class);
            for (int slot = 0; slot < 205; slot++) items.insert(new Item(base + slot, 7, slot, 0));
            data.flush();
            GroupKeys group = GroupKeys.of(7L);
            for (int n : List.of(1, 2, 7, 8, 32, 33, 99, 100, 101, 107, 108, 128, 201, 205, 205)) {
                for (int slot = 0; slot < n; slot++) items.update(group, slot, item -> item.amount = item.slot + n);
                data.flush();
                assertEquals(n, count(source, "SELECT COUNT(*) FROM managame_it_item WHERE amount = slot + " + n
                        + " AND uid = " + base + " + slot"));
            }
            execute(source, "DELETE FROM managame_it_item WHERE slot IN (5, 197)");
            for (int slot = 0; slot < 205; slot++) items.update(group, slot, item -> item.amount++);
            assertThrows(DataException.class, data::flush);
            assertEquals(203, count(source, "SELECT COUNT(*) FROM managame_it_item WHERE amount = slot + 206"));
            assertEquals(List.of(5, 197), failures.all().stream().map(f -> ((Item) f.value()).slot).sorted().toList());
        } finally {
            execute(source, "DROP TABLE IF EXISTS managame_it_item");
        }
    }
}
