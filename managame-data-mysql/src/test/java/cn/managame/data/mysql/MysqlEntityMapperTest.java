package cn.managame.data.mysql;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.DataException;
import cn.managame.data.DataOperation;
import cn.managame.data.GameData;
import cn.managame.data.GroupKeys;
import cn.managame.data.SingleRepository;
import cn.managame.data.annotation.Id;
import cn.managame.data.annotation.Preload;
import cn.managame.data.annotation.Repository;
import cn.managame.data.mysql.Fixtures.Database;
import cn.managame.data.mysql.Fixtures.Item;
import cn.managame.data.mysql.Fixtures.Items;
import cn.managame.data.mysql.Fixtures.Json;
import cn.managame.data.mysql.Fixtures.Player;
import cn.managame.data.mysql.Fixtures.Players;
import cn.managame.data.mysql.Fixtures.ReportedFailures;
import cn.managame.data.mysql.annotation.Table;
import cn.managame.data.spi.Change;
import cn.managame.data.spi.EntityType;
import cn.managame.data.spi.UnknownWriteResultException;
import java.sql.BatchUpdateException;
import java.sql.SQLException;
import java.sql.SQLSyntaxErrorException;
import java.sql.SQLTransactionRollbackException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class MysqlEntityMapperTest {
    private final Database database = Fixtures.database();
    private final ReportedFailures reported = new ReportedFailures();
    private final GameData data = GameData.builder()
            .repositories(new MysqlEntityMapper(database, new Json()), List.of(Players.class, Items.class))
            .errorHandler(reported).flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofMinutes(2)).shutdownTimeout(Duration.ZERO).build();
    private final Players players = data.repository(Players.class);
    private final Items items = data.repository(Items.class);

    @AfterEach
    void close() {
        try {
            data.close();
        } catch (DataException e) {
            // a test that leaves changes unwritten on purpose
        }
    }

    private List<List<Object>> players() { return database.rows("SELECT id, name, level, gold, items FROM player ORDER BY id"); }

    private List<List<Object>> items() { return database.rows("SELECT uid, player_id, slot, config_id, amount FROM item ORDER BY uid"); }

    @Test
    void anApplicationUniqueIndexDoesNotExpandTheBatchOrLoseTheOriginalRows() {
        database.execute("CREATE UNIQUE INDEX uk_slot ON item(player_id, slot)");
        database.execute("INSERT INTO item VALUES (1, 100, 0, 5001, 1), (2, 100, 1, 5002, 1)");
        try (GameData one = GameData.builder().repositories(new MysqlEntityMapper(database), List.of(Items.class))
                .errorHandler(reported).flushInterval(Duration.ofMinutes(1)).batchSize(1).build()) {
            Items bag = one.repository(Items.class);
            GroupKeys key = GroupKeys.of(100L);
            bag.delete(bag.get(key, 0));
            bag.delete(bag.get(key, 1));
            bag.insert(new Item(1, 100, 1, 5001, 1));
            bag.insert(new Item(2, 100, 0, 5002, 1));
            assertThrows(DataException.class, one::flush);
            assertEquals(2, reported.all().size());
            assertEquals(List.of(List.of(1L, 0), List.of(2L, 1)), database.rows("SELECT uid, slot FROM item ORDER BY uid"));
        }
    }

    @Test
    void readsIndexesOnceForEachTable() {
        assertEquals(2, database.indexReads.get());
    }

    @Test
    void aFailedRollbackNeverCommitsPartialChangesByRestoringAutoCommit() {
        database.refuseRollback = true;
        SQLException error = assertThrows(SQLException.class, () -> Jdbc.inTransaction(database, connection -> {
            try (var insert = connection.createStatement()) {
                insert.execute("INSERT INTO player VALUES (1, 'ann', 1, 0, NULL)");
            }
            throw new SQLException("second insert failed");
        }));
        assertEquals("rollback refused", error.getSuppressed()[0].getMessage());
        assertTrue(players().isEmpty());
    }

    @Test
    void aRejectedInsertCannotBlockOtherPlayersOrOverwriteAnExistingId() {
        database.execute("INSERT INTO player VALUES (1, 'original', 1, 0, NULL), (2, 'old', 1, 0, NULL)");
        players.insert(new Player(1, "dup"));
        assertThrows(DataException.class, data::flush);
        assertThrows(IllegalStateException.class, () -> players.update(1L, player -> player.name = "lost"));
        assertThrows(IllegalStateException.class, () -> players.update(new Player(1, "lost")));
        assertThrows(IllegalStateException.class, () -> players.delete(1L));
        players.update(2L, player -> player.name = "new");
        players.insert(new Player(3, "ok"));
        data.flush();
        assertEquals(List.of("original", "new", "ok"), players().stream().map(row -> row.get(1)).toList());
        assertEquals(1, reported.all().size());
    }

    @Test
    void aBadReplacementDoesNotBlockInsertsOrUpdates() {
        database.execute("INSERT INTO player VALUES (1, 'ann', 1, 0, NULL), (2, 'old', 1, 0, NULL)");
        players.delete(1L);
        players.insert(new Player(1, "too-long-name"));
        players.update(2L, player -> player.name = "new");
        players.insert(new Player(3, "ok"));
        assertThrows(DataException.class, data::flush);
        assertEquals(List.of("ann", "new", "ok"), players().stream().map(row -> row.get(1)).toList());
        assertEquals(0, data.stats().entities().getFirst().waiting());
        assertEquals(1, reported.all().size());
        players.update(1L, player -> player.name = "fixed");
        data.flush();
        assertEquals("fixed", players().getFirst().get(1));
    }

    @Test
    void writesRowsWithJsonColumns() {
        Player player = new Player(1, "ann");
        player.items.put(1001, 5L);
        players.insert(player);
        data.flush();
        assertEquals(List.of(List.of(1L, "ann", 1, 0L, "{\"1001\":5}")), players());

        player.level = 2;
        player.gold = 100;
        players.update(player);
        players.insert(new Player(2, "bob"));
        data.flush();
        assertEquals(List.of(List.of(1L, "ann", 2, 100L, "{\"1001\":5}"), List.of(2L, "bob", 1, 0L, "{}")), players());

        players.delete(1L);
        data.flush();
        assertEquals(1, players().size());
    }

    @Repository
    @Preload
    static final class AllPlayers extends SingleRepository<Long, Player> {}

    @Test
    void preloadsAWholeTable() {
        database.execute("INSERT INTO player VALUES (7, 'bob', 3, 50, '{\"1001\":2}')");
        database.execute("INSERT INTO player VALUES (8, 'cid', 1, 0, '{}')");
        try (GameData preloaded = GameData.builder().errorHandler(new ReportedFailures())
                .repositories(new MysqlEntityMapper(database, new Json()), List.of(AllPlayers.class)).build()) {
            AllPlayers all = preloaded.repository(AllPlayers.class);
            assertEquals(Set.of(7L, 8L), all.all().stream().map(player -> player.id).collect(Collectors.toSet()));
            assertEquals(2L, all.get(7L).items.get(1001));
        }
    }

    @Test
    void loadsJsonIntoTheCollectionTheFieldIsInitializedWith() {
        database.execute("INSERT INTO player VALUES (7, 'bob', 3, 50, '{\"1001\":2}')");
        Player player = players.get(7L);
        assertEquals(3, player.level);
        assertEquals(2L, player.items.get(1001));
        assertInstanceOf(ConcurrentHashMap.class, player.items);
    }

    @Test
    void updatesManyRowsInOneBatch() {
        for (long id = 1; id <= 250; id++) players.insert(new Player(id, "p" + id));
        data.flush();
        for (long id = 1; id <= 250; id++) players.update(id, player -> player.level = (int) player.id);
        data.flush();
        assertEquals(List.of(List.of(250)), database.rows("SELECT level FROM player WHERE id = 250"));
        assertEquals(List.of(List.of(250L)), database.rows("SELECT COUNT(*) FROM player WHERE level = id"));
        players.update(1L, player -> player.gold++);
        data.flush();
        assertEquals(Set.of("INSERT INTO `player` (`id`, `name`, `level`, `gold`, `items`) VALUES (?, ?, ?, ?, ?)",
                "UPDATE `player` SET `name` = ?, `level` = ?, `gold` = ?, `items` = ? WHERE `id` = ?"), database.prepared);
    }

    @Test
    void deletesAnyBatchSizeWithTheSameStatement() {
        StringBuilder values = new StringBuilder();
        for (long id = 1; id <= 250; id++) values.append(id == 1 ? "" : ", ").append("(").append(id).append(", 'p', 1, 0, '{}')");
        database.execute("INSERT INTO player VALUES " + values);
        for (long id = 1; id <= 120; id++) players.delete(id);
        data.flush();
        assertEquals(List.of(List.of(130L)), database.rows("SELECT COUNT(*) FROM player"));
        players.delete(121L);
        data.flush();
        assertEquals(Set.of("DELETE FROM `player` WHERE `id` = ?"), database.prepared);
        assertEquals(List.of(List.of(129L)), database.rows("SELECT COUNT(*) FROM player"));
    }

    @Test
    void loadsGroupsAndDeletesBeforeInsertsSoAUniqueSlotCanBeReused() {
        database.execute("CREATE UNIQUE INDEX uk_slot ON item(player_id, slot)");
        database.execute("INSERT INTO item VALUES (1, 100, 0, 5001, 1), (2, 100, 1, 5002, 3), (3, 200, 0, 5001, 9)");
        assertEquals(2, items.getGroup(GroupKeys.of(100L)).size());
        items.delete(items.get(GroupKeys.of(100L), 0));
        items.insert(new Item(4, 100, 0, 5004, 1));   // the same (player_id, slot), unique in the table
        data.flush();
        assertEquals(List.of(List.of(2L, 100L, 1, 5002, 3), List.of(3L, 200L, 0, 5001, 9), List.of(4L, 100L, 0, 5004, 1)), items());
    }

    @Test
    void tradesSlotsAcrossBatchesWithOnlyAGroupIndex() {
        database.execute("INSERT INTO item VALUES (1, 100, 0, 5001, 1), (2, 100, 1, 5002, 1), (3, 100, 2, 5003, 1)");
        try (GameData twoABatch = GameData.builder().repositories(new MysqlEntityMapper(database, new Json()), List.of(Items.class))
                .errorHandler(reported).flushInterval(Duration.ofMinutes(1)).batchSize(2).build()) {
            Items bags = twoABatch.repository(Items.class);
            Map<Integer, Item> bag = bags.getGroup(GroupKeys.of(100L));
            Item first = bag.get(0), second = bag.get(1), third = bag.get(2);
            for (Item item : List.of(first, second, third)) bags.delete(item);
            first.slot = 1;
            second.slot = 2;
            third.slot = 0;
            for (Item item : List.of(first, second, third)) bags.insert(item);
            twoABatch.flush();
        }
        assertEquals(List.of(List.of(1L, 1), List.of(2L, 2), List.of(3L, 0)), database.rows("SELECT uid, slot FROM item ORDER BY uid"));
        assertEquals(List.of(), reported.all());
    }

    @Test
    void dropsARowItsDataBreaksAndWritesTheOthers() {
        players.insert(new Player(1, "ann"));
        Player longName = new Player(2, "a name longer than the column");
        players.insert(longName);
        players.insert(new Player(3, "cid"));
        assertThrows(DataException.class, data::flush);
        assertEquals(List.of(1L, 3L), players().stream().map(row -> row.getFirst()).toList());
        assertSame(longName, reported.all().getFirst().value());
        assertInstanceOf(SQLException.class, reported.all().getFirst().cause());
    }

    @Test
    void retriesOnlyTheOriginalInsertAfterConnectionFailure() {
        database.execute("INSERT INTO player VALUES (1, 'original', 1, 0, NULL)");
        players.insert(new Player(1, "dup"));
        players.insert(new Player(2, "bob"));
        database.refuseNextConnection = true;
        assertThrows(DataException.class, data::flush);
        data.flush();
        assertEquals(List.of("original", "bob"), players().stream().map(row -> row.get(1)).toList());
        assertEquals(1, reported.all().size());
        assertEquals(3, data.stats().entities().getFirst().failures());
    }

    @Test
    void givesUpAfterTwoExplicitRollbacksWithoutSplitting() {
        players.insert(new Player(1, "ann"));
        players.insert(new Player(2, "bob"));
        database.commitFailure = new SQLTransactionRollbackException("rolled back");
        assertThrows(DataException.class, data::flush);
        assertEquals(2, data.stats().entities().getFirst().failures());
        assertEquals(2, reported.all().size());
        database.commitFailure = null;
        data.flush();
        assertEquals(List.of(), players());
    }

    @Test
    void reportsAnUnrecognizedCommitFailureWithoutReplay() {
        players.insert(new Player(1, "ann"));
        players.insert(new Player(2, "bob"));
        database.commitFailure = new SQLException("unclassified", "HY000", 1290);
        assertThrows(DataException.class, data::flush);
        assertEquals(1, data.stats().entities().getFirst().failures());
        assertEquals(2, reported.all().size());
        assertInstanceOf(UnknownWriteResultException.class, reported.all().getFirst().cause());
        database.commitFailure = null;
        data.flush();
        assertEquals(List.of(), players());
    }

    @Test
    void classifiesJdbcFailuresByTypeEvenWhenWrappedOrMissingAState() {
        var mapper = new MysqlEntityMapper(database);
        var batch = new BatchUpdateException();
        batch.setNextException(new SQLTransactionRollbackException("deadlock"));
        assertTrue(mapper.isRetryable(batch));
        assertFalse(mapper.isRetryable(new SQLSyntaxErrorException("missing column")));
        assertFalse(mapper.isRetryable(new SQLException("unclassified", "40001")));
    }

    @Test
    void onlyTypedTemporaryFailuresRetryEvenWithVendorCodes() {
        MysqlEntityMapper mapper = new MysqlEntityMapper(database);
        assertFalse(mapper.isRetryable(new SQLException("unclassified", "HY000", 1290)));
        assertFalse(new MysqlLogWriter(database).isRetryable(new SQLException("unclassified", "HY000", 1290)));
        assertTrue(mapper.isRetryable(new IllegalStateException(new SQLTransactionRollbackException("rollback"))));
        assertTrue(mapper.isRetryable(new SQLTransientConnectionException("no connection")), "what every mapper tries again");
        assertFalse(mapper.isRetryable(new UnknownWriteResultException(new SQLTransientConnectionException("lost reply"))));
        assertFalse(mapper.isRetryable(new SQLException("lock wait", "HY000", 1205)));
        var suppressed = new SQLException("batch rejected");
        suppressed.addSuppressed(new SQLTransactionRollbackException("deadlock"));
        assertTrue(mapper.isRetryable(suppressed));
        assertFalse(mapper.isRetryable(new SQLException("Data too long for column", "22001", 1406)));
        assertFalse(mapper.isRetryable(new SQLException("Duplicate entry", "23000", 1062)));
        assertFalse(mapper.isRetryable(new IllegalArgumentException("cannot encode")));
    }

    @Test
    void neverReplacesAnInsertWhoseCommitWasNotAcknowledged() {
        players.insert(new Player(1, "ann"));
        database.failAfterNextCommit = true;
        assertThrows(DataException.class, data::flush);
        data.flush();
        assertEquals(1, players().size());
        assertEquals(1, data.stats().entities().getFirst().failures());
        assertEquals(1, reported.all().size());
        assertInstanceOf(UnknownWriteResultException.class, reported.all().getFirst().cause());
    }

    @Test
    void anUpdateOfAKeyOnlyTableRejectsOnlyMissingRows() {
        database.execute("CREATE TABLE marker (id BIGINT DEFAULT 0 PRIMARY KEY)");
        database.execute("INSERT INTO marker VALUES (1)");
        try (var other = GameData.builder().repositories(new MysqlEntityMapper(database), List.of(Markers.class))
                .errorHandler(reported).flushInterval(Duration.ofMinutes(1)).build()) {
            var repo = other.repository(Markers.class);
            for (long id : List.of(1L, 2L)) {
                var marker = new Marker();
                marker.id = id;
                repo.update(marker);
            }
            assertThrows(DataException.class, other::flush);
            assertEquals(Set.of("SELECT `id` FROM `marker` WHERE `id` = ?"), database.prepared);
            assertEquals(List.of(List.of(1L)), database.rows("SELECT id FROM marker ORDER BY id"));
            assertEquals(1, reported.all().size());
            assertEquals(2L, ((Marker) reported.all().getFirst().value()).id);
        }
    }

    @Test
    void keyOnlyUpdatesValidateTheRecordedIdBeforeOpeningAConnection() {
        record Row(Long id, Marker entity) implements Change {}
        var mapper = new MysqlEntityMapper(database);
        var type = EntityType.of(Marker.class);
        mapper.prepare(type);
        var marker = new Marker();
        marker.id = 1;
        database.refuseNextConnection = true;
        assertThrows(IllegalArgumentException.class, () -> mapper.write(type, DataOperation.UPDATE, List.of(new Row(2L, marker))));
        marker.id = 0;
        assertThrows(IllegalArgumentException.class, () -> mapper.write(type, DataOperation.UPDATE, List.of(new Row(0L, marker))));
        assertTrue(database.refuseNextConnection);
    }

    @Table(name = "marker")
    static class Marker { @Id long id; }

    @Repository
    static class Markers extends SingleRepository<Long, Marker> {}

    @Test
    void insertsAndUpdatesUseRecordedKeysDuringAnUpdate() {
        var group = GroupKeys.of(10L);
        items.insert(new Item(1, 10, 20, 101, 1));
        flushDuringKeyChange(group);
        assertEquals(List.of(List.of(1L, 10L, 20, 101, 1)), items());

        items.update(group, 20, item -> item.amount++);
        flushDuringKeyChange(group);
        assertEquals(List.of(List.of(1L, 10L, 20, 101, 2)), items());
    }

    private void flushDuringKeyChange(GroupKeys group) {
        assertThrows(IllegalArgumentException.class, () -> items.update(group, 20, item -> {
            item.playerId = 33;
            item.slot = 44;
            item.uid = 99;
            assertTimeoutPreemptively(Duration.ofSeconds(5), data::flush);
        }));
    }

    @Test
    void aMissingRowDoesNotStopUpdatesOfOtherSlots() {
        database.execute("CREATE UNIQUE INDEX uk_slot ON item(player_id, slot)");
        database.execute("INSERT INTO item VALUES (1, 10, 1, 101, 1), (2, 10, 2, 102, 2), (3, 10, 3, 103, 3)");
        try (var other = GameData.builder().repositories(new MysqlEntityMapper(database), List.of(Items.class))
                .errorHandler(reported).flushInterval(Duration.ofMinutes(1)).build()) {
            var bag = other.repository(Items.class);
            for (int slot = 1; slot <= 3; slot++) bag.update(GroupKeys.of(10L), slot, item -> item.amount *= 10);
            database.execute("DELETE FROM item WHERE uid = 2");
            assertThrows(DataException.class, other::flush);
            assertEquals(List.of(List.of(1L, 10L, 1, 101, 10), List.of(3L, 10L, 3, 103, 30)), items());
            assertEquals(1, reported.all().size());
            assertEquals(2, ((Item) reported.all().getFirst().value()).slot);
        }
    }

    @Test
    void updatesEncodeValuesOnlyOnce() {
        database.execute("CREATE UNIQUE INDEX uk_name ON player(name)");
        int[] encoded = {0};
        JsonCodec codec = new JsonCodec() {
            @Override public String encode(Object value) { return "encoded" + ++encoded[0]; }
            @Override public Object decode(String json, java.lang.reflect.Type type) { throw new AssertionError(); }
        };
        try (var other = GameData.builder().repositories(new MysqlEntityMapper(database, codec), List.of(Players.class))
                .errorHandler(reported).flushInterval(Duration.ofMinutes(1)).build()) {
            database.execute("INSERT INTO player (id, name) VALUES (5, 'ann')");
            other.repository(Players.class).update(new Player(5, "ann"));
            other.flush();
            assertEquals(List.of(List.of(5L, "ann", "encoded1")), database.rows("SELECT id, name, items FROM player"));
            assertEquals(1, encoded[0]);
        }
    }

    @Test
    void anUpdateNeverRecreatesARow() {
        database.execute("INSERT INTO player VALUES (1, 'ann', 1, 0, NULL)");
        Player player = players.get(1L);
        database.execute("DELETE FROM player");
        player.level = 3;
        players.update(player);
        assertThrows(DataException.class, data::flush);
        assertTrue(players().isEmpty());
        assertEquals(1, reported.all().size());
        assertSame(player, reported.all().getFirst().value());
        assertTrue(reported.all().getFirst().cause().getMessage().contains("@Id"));
    }

    @Table(name = "player")
    static class WithMissingColumn {
        @Id long id;
        long missing;
    }

    static class WithoutTable {
        @Id long id;
    }

    @Table(name = "player")
    static class WithJson {
        @Id long id;
        List<String> titles = new CopyOnWriteArrayList<>();
    }

    @Repository
    static final class MissingColumns extends SingleRepository<Long, WithMissingColumn> {}

    @Repository
    static final class WithoutTables extends SingleRepository<Long, WithoutTable> {}

    @Repository
    static final class WithJsons extends SingleRepository<Long, WithJson> {}

    @Test
    void refusesAMappingThatDoesNotFitAtBuild() {
        MysqlEntityMapper withoutCodec = MysqlEntityMapper.builder(database).createMissing(false).build();   // the tables are the application's
        assertEquals(DATA_LOAD_FAILED, assertThrows(DataException.class,
                () -> GameData.builder().errorHandler(new ReportedFailures()).repositories(withoutCodec, List.of(MissingColumns.class)).build()).errorCode());
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).repositories(withoutCodec, List.of(WithoutTables.class)).build());
        assertThrows(IllegalStateException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).repositories(withoutCodec, List.of(WithJsons.class)).build());
    }

    @Test
    void anUpdateNeverWritesToAnotherIdWithTheSameUniqueValue() {
        database.execute("CREATE UNIQUE INDEX uk_name ON player(name)");
        database.execute("INSERT INTO player VALUES (1, 'ann', 1, 100, NULL), (2, 'bob', 1, 5, NULL), (3, 'cid', 1, 7, NULL)");
        try (GameData guarded = GameData.builder().repositories(new MysqlEntityMapper(database, new Json()), List.of(Players.class))
                .errorHandler(reported).flushInterval(Duration.ofMinutes(1)).build()) {
            Players repo = guarded.repository(Players.class);
            Player conflict = new Player(3, "ann");
            conflict.gold = 300;
            repo.update(conflict);
            repo.update(new Player(2, "bob"));
            assertThrows(DataException.class, guarded::flush);
            assertSame(conflict, reported.all().getFirst().value());
            assertEquals(List.of(List.of(1L, 100L), List.of(2L, 0L), List.of(3L, 7L)), database.rows("SELECT id, gold FROM player ORDER BY id"));
            repo.update(2L, player -> player.level = 4);
            guarded.flush();
            repo.update(2L, player -> player.level = 4);
            guarded.flush();
            assertEquals(List.of(List.of(4)), database.rows("SELECT level FROM player WHERE id=2"));
        }
    }
}
