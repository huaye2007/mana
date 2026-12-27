package cn.managame.data;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.Fixtures.AllPlayers;
import cn.managame.data.Fixtures.Player;
import cn.managame.data.Fixtures.Players;
import cn.managame.data.Fixtures.ReportedFailures;
import cn.managame.data.annotation.Id;
import cn.managame.data.annotation.Repository;
import cn.managame.data.spi.EntityType;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class SingleRepositoryTest {
    private final MemoryMapper database = new MemoryMapper();
    // A flush interval long enough that only flush() writes, so each test decides when.
    private GameData data = start(Duration.ofMinutes(1), Duration.ofMinutes(2));
    private Players players = data.repository(Players.class);

    @AfterEach
    void close() { data.close(); }

    private GameData start(Duration flushInterval, Duration cacheExpire) {
        return GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(Players.class))
                .flushInterval(flushInterval).cacheExpire(cacheExpire).build();
    }

    private List<Object> levels() { return database.rows(Player.class).stream().map(row -> row.get("level")).toList(); }

    static class Account { @Id String name; }
    @Repository
    static class Accounts extends SingleRepository<String, Account> {}
    static class Zone { @Id int id; }
    @Repository
    static class Zones extends SingleRepository<Integer, Zone> {}

    @Test
    void comparesPrimitiveIdsOutsideTheBoxCacheAndChecksCallbackChanges() {
        try (var game = GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(Zones.class))
                .flushInterval(Duration.ofMinutes(1)).build()) {
            var zones = game.repository(Zones.class);
            var zone = new Zone();
            assertThrows(IllegalArgumentException.class, () -> zones.insert(zone));
            zone.id = 5000;
            zones.insert(zone);
            game.flush();
            assertTrue(zones.update(5000, row -> {}));
            game.flush();
            assertThrows(IllegalArgumentException.class, () -> zones.update(5000, row -> row.id = 0));
            assertEquals(5000, zones.get(5000).id);
            assertThrows(IllegalStateException.class, () -> zones.update(5000, row -> {
                row.id = 0;
                throw new IllegalStateException("failed update");
            }));
            assertEquals(5000, zones.get(5000).id);
            assertEquals(0, game.stats().entities().getFirst().waiting());
        }
    }

    @Test
    void rejectsUnsetIdsBeforeLoadingOrRecordingChanges() {
        assertThrows(IllegalArgumentException.class, () -> players.get(null));
        assertThrows(IllegalArgumentException.class, () -> players.get(0L));
        assertThrows(IllegalArgumentException.class, () -> players.getOrCreate(0L, key -> { throw new AssertionError(); }));
        assertThrows(IllegalArgumentException.class, () -> players.insert(new Player()));
        assertThrows(IllegalArgumentException.class, () -> players.update(new Player()));
        assertThrows(IllegalArgumentException.class, () -> players.delete(0L));
        try (var accounts = GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(Accounts.class)).build()) {
            var repository = accounts.repository(Accounts.class);
            assertThrows(IllegalArgumentException.class, () -> repository.get(""));
            assertThrows(IllegalArgumentException.class, () -> repository.get("  \t"));
            assertThrows(IllegalArgumentException.class, () -> repository.insert(new Account()));
        }
        assertEquals(0, database.loads.get());
        assertEquals(0, data.stats().entities().getFirst().waiting());
    }

    @Test
    void rejectsInvalidIdsLoadedByCustomMappersAndDuringPreload() {
        var storage = new MemoryMapper() {
            @Override public Object load(EntityType type, Object id) { return new Player(); }
            @Override public List<Object> loadTable(EntityType type) { return List.of(new Player()); }
        };
        try (var lazy = GameData.builder().errorHandler(new ReportedFailures()).repositories(storage, List.of(Players.class)).build()) {
            assertEquals(DATA_LOAD_FAILED, assertThrows(DataException.class, () -> lazy.repository(Players.class).get(1L)).errorCode());
        }
        var builder = GameData.builder().errorHandler(new ReportedFailures()).repositories(storage, List.of(AllPlayers.class));
        assertEquals(DATA_LOAD_FAILED, assertThrows(DataException.class, builder::build).errorCode());
    }

    @Test
    void onlyTheIdValidatedAtRegistrationCanReachStorage() {
        var player = new Player(7, "p");
        players.insert(player);
        player.id = 0;
        assertThrows(IllegalArgumentException.class, () -> players.update(player));
        data.flush();
        assertEquals(7L, database.rows(Player.class).getFirst().get("id"));
    }

    @Test
    void anInvalidCallbackCannotCancelAnEarlierInsert() {
        var player = new Player(7, "p");
        players.insert(player);
        assertThrows(IllegalArgumentException.class, () -> players.update(7L, row -> {
            row.id = 99;
            assertTimeoutPreemptively(Duration.ofSeconds(5), data::flush);
        }));
        assertEquals(7L, player.id);
        assertEquals(7L, database.rows(Player.class).getFirst().get("id"));
        assertEquals(0, data.stats().entities().getFirst().dropped());
    }

    @Test
    void writesInsertsUpdatesAndDeletes() {
        Player player = new Player(1, "ann");
        player.items.put(1001, 5L);
        players.insert(player);
        data.flush();
        assertEquals(Map.of("id", 1L, "name", "ann", "level", 1, "gold", 0L, "items", Map.of(1001, 5L)), database.rows(Player.class).getFirst());

        player.level = 2;
        players.update(player);
        data.flush();
        assertEquals(List.of(2), levels());

        players.delete(1L);
        data.flush();
        assertEquals(List.of(), database.rows(Player.class));
        assertNull(players.get(1L));
    }

    @Test
    void loadsOnceAndKeepsTheEntityInMemory() {
        Player stored = new Player(7, "bob");
        stored.level = 3;
        database.put(Player.class, stored);
        Player player = players.get(7L);
        assertNotSame(stored, player);
        assertEquals(3, player.level);
        stored.level = 9;
        database.put(Player.class, stored);
        assertSame(player, players.get(7L));
        assertEquals(3, players.get(7L).level);
    }

    @Test
    void remembersIdsThatDoNotExist() {
        assertNull(players.get(5L));
        database.put(Player.class, new Player(5, "eve"));
        assertNull(players.get(5L), "the database is not asked twice");
        assertThrows(IllegalStateException.class, () -> players.update(new Player(5, "eve")));
        players.delete(5L);   // known not to exist: nothing to do
        data.flush();
        assertEquals(1, database.rows(Player.class).size());
    }

    @Test
    void refusesToInsertAnIdInMemory() {
        players.insert(new Player(1, "ann"));
        assertThrows(IllegalStateException.class, () -> players.insert(new Player(1, "ann")));
    }

    @Test
    void writesARowChangedManyTimesOnce() {
        Player player = new Player(1, "ann");
        players.insert(player);
        for (int level = 2; level <= 10; level++) {
            player.level = level;
            players.update(player);
        }
        data.flush();
        assertEquals(List.of(10), levels());

        players.insert(new Player(2, "bob"));
        players.delete(2L);
        data.flush();
        assertEquals(1, database.rows(Player.class).size(), "inserted and deleted before a write: nothing to write");
    }

    @Test
    void replacesARowDeletedAndInsertedAgain() {
        database.put(Player.class, new Player(3, "old"));
        assertEquals("old", players.get(3L).name);
        players.delete(3L);
        players.insert(new Player(3, "new"));
        data.flush();
        assertEquals("new", database.rows(Player.class).getFirst().get("name"));
    }

    @Test
    void createsAndChangesInOneCall() {
        Player created = players.getOrCreate(4L, id -> new Player(id, "dan"));
        assertSame(created, players.getOrCreate(4L, id -> new Player(id, "other")));
        assertTrue(players.update(4L, player -> player.gold += 30));
        assertFalse(players.update(99L, player -> player.gold += 30));
        assertThrows(IllegalArgumentException.class, () -> players.getOrCreate(8L, id -> new Player(9, "x")));
        data.flush();
        assertEquals(30L, database.rows(Player.class).getFirst().get("gold"));
    }

    @Test
    void loadsAnIdOnceForThreadsAskingAtOnce() throws Exception {
        database.put(Player.class, new Player(7, "bob"));
        database.loadGate = new CountDownLatch(1);
        List<Future<Player>> asked = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8; i++) asked.add(threads.submit(() -> players.get(7L)));
            while (database.loads.get() == 0) Thread.onSpinWait();
            Thread.sleep(50);   // the others ask while the first load waits at the gate
            database.loadGate.countDown();
            Player first = asked.getFirst().get();
            for (Future<Player> player : asked) assertSame(first, player.get());
        }
        assertEquals(1, database.loads.get());
    }

    @Test
    void aFailedLoadIsRetriedOnTheNextGet() {
        database.put(Player.class, new Player(7, "bob"));
        database.unreachable = true;
        DataException failure = assertThrows(DataException.class, () -> players.get(7L));
        assertEquals(DATA_LOAD_FAILED, failure.errorCode());
        database.unreachable = false;
        Player loaded = players.get(7L);
        assertEquals("bob", loaded.name);
        assertSame(loaded, players.get(7L));
        assertEquals(2, database.loads.get());
    }

    @Test
    void anExpiredEntityComesBackUnwrittenAsTheSameInstance() {
        data.close();
        data = start(Duration.ofMinutes(1), Duration.ofNanos(1));
        players = data.repository(Players.class);
        Player player = new Player(1, "ann");
        players.insert(player);
        assertSame(player, players.get(1L), "the waiting change is the newest state");
        assertEquals(0, database.loads.get());

        data.flush();
        Player loaded = players.get(1L);
        assertNotSame(player, loaded);
        assertEquals("ann", loaded.name);
        assertEquals(1, database.loads.get());

        players.delete(1L);
        assertNull(players.get(1L));
        assertEquals(1, database.loads.get(), "a pending delete hides the stored row");
    }

    @Test
    void forgetsEntitiesUnusedForCacheExpire() throws InterruptedException {
        data.close();
        data = start(Duration.ofMillis(20), Duration.ofMillis(100));
        players = data.repository(Players.class);
        Player stored = new Player(6, "fay");
        database.put(Player.class, stored);
        assertEquals(1, players.get(6L).level);
        stored.level = 4;
        database.put(Player.class, stored);
        // Each look uses the entry again, so looks are spaced wider than cacheExpire.
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        do Thread.sleep(300);
        while (players.get(6L).level != 4 && System.nanoTime() < deadline);
        assertEquals(4, players.get(6L).level);
    }

    @Test
    void closeWritesWhatWaitsAndRefusesChanges() {
        Player player = new Player(1, "ann");
        players.insert(player);
        data.close();
        assertEquals(1, database.rows(Player.class).size());
        assertThrows(IllegalStateException.class, () -> players.update(player));
        assertThrows(IllegalStateException.class, () -> players.update(1L, row -> row.name = "changed"));
        assertEquals("ann", player.name);
        assertThrows(IllegalStateException.class, () -> players.update(3L, row -> row.level++));
        assertEquals(0, database.loads.get());
        assertThrows(IllegalStateException.class, () -> players.getOrCreate(2L, id -> { throw new AssertionError("factory ran"); }));
        assertSame(player, players.getOrCreate(1L, id -> { throw new AssertionError("factory ran"); }));
        assertSame(player, players.get(1L), "reads keep working");
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void checksKeyTypes() {
        assertThrows(IllegalArgumentException.class, () -> ((SingleRepository) players).get(1));
    }
}
