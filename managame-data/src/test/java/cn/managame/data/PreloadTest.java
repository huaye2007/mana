package cn.managame.data;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.managame.data.Fixtures.AllItems;
import cn.managame.data.Fixtures.AllPlayers;
import cn.managame.data.Fixtures.Item;
import cn.managame.data.Fixtures.Items;
import cn.managame.data.Fixtures.Player;
import cn.managame.data.Fixtures.Players;
import cn.managame.data.Fixtures.ReportedFailures;
import cn.managame.data.spi.Change;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Repositories marked for preload keep the whole table in memory from build on, never asked again. */
class PreloadTest {
    private final MemoryMapper database = new MemoryMapper();
    private GameData data;
    private AllPlayers players;
    private AllItems items;

    /** Rows a server that ran before this one left: players 1 and 2, the items of player 1. */
    @BeforeEach
    void start() {
        try (GameData earlier = GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(Players.class, Items.class)).build()) {
            earlier.repository(Players.class).insert(new Player(1, "ann"));
            earlier.repository(Players.class).insert(new Player(2, "bob"));
            earlier.repository(Items.class).insert(new Item(11, 1, 0, 5001, 1));
            earlier.repository(Items.class).insert(new Item(12, 1, 1, 5002, 1));
        }
        data = GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(AllPlayers.class, AllItems.class))
                .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofNanos(1)).build();
        players = data.repository(AllPlayers.class);
        items = data.repository(AllItems.class);
    }

    @AfterEach
    void close() { data.close(); }

    private Set<Long> playerIds() { return players.all().stream().map(player -> player.id).collect(Collectors.toSet()); }

    @Test
    void rejectsDuplicateIdsDuringDirectPreload() {
        MemoryMapper repeated = new MemoryMapper() {
            @Override public List<Object> loadTable(EntityType type) {
                return List.of(new Player(1, "ann"), new Player(1, "bob"));
            }
        };
        DataException failure = assertThrows(DataException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                .repositories(repeated, List.of(AllPlayers.class)).build());
        assertEquals(DATA_LOAD_FAILED, failure.errorCode());
    }

    @Test
    void rejectsRepeatedIdsInDifferentSlotsOrGroupsDuringPreload() {
        for (long owner : List.of(1L, 2L)) {
            var repeated = new MemoryMapper() {
                @Override public List<Object> loadTable(EntityType type) {
                    return List.of(new Item(11, 1, 0, 1, 1), new Item(11, owner, 1, 1, 1));
                }
            };
            var failure = assertThrows(DataException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                    .repositories(repeated, List.of(AllItems.class)).build().close());
            assertEquals(DATA_LOAD_FAILED, failure.errorCode());
        }
    }

    @Test
    void rejectsDuplicateMapKeysDuringDirectPreload() {
        MemoryMapper repeated = new MemoryMapper() {
            @Override public List<Object> loadTable(EntityType type) {
                return List.of(new Item(1, 10, 1, 1, 1), new Item(2, 20, 1, 1, 1), new Item(3, 10, 1, 1, 1));
            }
        };
        DataException failure = assertThrows(DataException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                .repositories(repeated, List.of(AllItems.class)).build());
        assertEquals(DATA_LOAD_FAILED, failure.errorCode());
    }

    @Test
    void loadsTheWholeTableAtBuildAndNeverAsksAgain() {
        assertEquals(2, database.tableLoads.get());
        int askedBefore = database.loads.get();   // by the server that ran before
        assertEquals("ann", players.get(1L).name);
        assertNull(players.get(3L));
        assertEquals("new", players.getOrCreate(4L, id -> new Player(id, "new")).name);
        assertEquals(2, items.getGroup(GroupKeys.of(1L)).size());
        assertEquals(0, items.getGroup(GroupKeys.of(2L)).size());
        assertEquals(askedBefore, database.loads.get(), "the database is never asked");
        assertEquals(3, data.stats().entities().getFirst().cached(), "ids that do not exist leave nothing in memory");
    }

    @Test
    void listsEverythingAndChangesAsUsual() {
        assertEquals(Set.of(1L, 2L), playerIds());
        players.insert(new Player(3, "cid"));
        players.delete(1L);
        assertEquals(Set.of(2L, 3L), playerIds());
        assertThrows(IllegalStateException.class, () -> players.update(new Player(9, "who")), "an id not in memory does not exist");
        players.delete(9L);

        items.insert(new Item(21, 2, 0, 5001, 1));
        assertEquals(Set.of(GroupKeys.of(1L), GroupKeys.of(2L)), items.all().keySet());
        items.deleteGroup(GroupKeys.of(1L));
        assertEquals(Set.of(GroupKeys.of(2L)), items.all().keySet());

        data.flush();
        assertEquals(List.of(2L, 3L), database.rows(Player.class).stream().map(row -> row.get("id")).toList());
        assertEquals(List.of(21L), database.rows(Item.class).stream().map(row -> row.get("uid")).toList());
    }

    @Test
    void allTracksNewGroupsAndGroupsRemovedByEitherDelete() {
        var view = items.all();
        var original = GroupKeys.of(1L);
        var other = GroupKeys.of(2L);
        Item added = new Item(21, 2, 0, 5001, 1);
        items.insert(added);
        assertSame(added, view.get(other).get(0));
        items.delete(added);
        assertEquals(Set.of(original), view.keySet());
        items.deleteGroup(original);
        assertEquals(Set.of(), view.keySet());
        items.insert(new Item(31, 1, 1, 5002, 1));
        assertEquals(31L, view.get(original).get(1).uid);
    }

    @Test
    void deletingTheLastItemReleasesTheGroup() {
        items.deleteGroup(GroupKeys.of(1L));
        for (int i = 2; i < 100; i++) {
            Item item = new Item(i, i, 1, 5001, 1);
            items.insert(item);
            items.delete(item);
        }
        assertEquals(0, data.stats().entities().getLast().cached());
        items.insert(new Item(101, 1, 0, 5002, 1));
        assertEquals(101, items.get(GroupKeys.of(1L), 0).uid);
        assertEquals(1, data.stats().entities().getLast().cached());
    }

    @Test
    void deletingTheLastSlotCannotLoseAnInsertIntoAnotherSlot() throws Exception {
        var key = GroupKeys.of(3L);
        try (var thread = Executors.newSingleThreadExecutor()) {
            for (long id = 100; id < 300; id += 2) {
                var old = new Item(id, 3, 0, 1, 1);
                var added = new Item(id + 1, 3, 1, 1, 1);
                items.insert(old);
                var delete = thread.submit(() -> items.delete(old));
                items.insert(added);
                delete.get(5, TimeUnit.SECONDS);
                assertEquals(Set.of(1), items.getGroup(key).keySet());
                assertSame(added, items.get(key, 1));
                items.delete(added);
            }
        }
    }

    @Test
    void keepsEverythingInMemory() {
        Player player = players.get(1L);
        Item item = items.get(GroupKeys.of(1L), 0);
        assertNotNull(player);
        assertNotNull(item);
        players.cleanUp();
        items.cleanUp();
        assertSame(player, players.get(1L));
        assertSame(item, items.get(GroupKeys.of(1L), 0));
        data.close();
        data = GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(Players.class)).flushInterval(Duration.ofMinutes(1)).build();
        assertThrows(IllegalStateException.class, () -> data.repository(Players.class).all(), "memory holds only some");
    }

    @Test
    void aMapperThatCannotLoadATableFailsTheBuild() {
        EntityMapper noTables = new EntityMapper() {
            @Override public void prepare(EntityType type) {}

            @Override public Object load(EntityType type, Object id) { return null; }

            @Override public List<Object> loadGroup(EntityType type, GroupKeys key) { return List.of(); }

            @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch) {}
        };
        DataException failure = assertThrows(DataException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).repositories(noTables, List.of(AllPlayers.class)).build());
        assertEquals(DATA_LOAD_FAILED, failure.errorCode());
        assertInstanceOf(UnsupportedOperationException.class, failure.getCause());
    }
}
