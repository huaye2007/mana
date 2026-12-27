package cn.managame.data.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import cn.managame.data.DataException;
import cn.managame.data.GameData;
import cn.managame.data.GroupKeys;
import cn.managame.data.GroupRepository;
import cn.managame.data.SingleRepository;
import cn.managame.data.annotation.GroupKey;
import cn.managame.data.annotation.Id;
import cn.managame.data.annotation.MapKey;
import cn.managame.data.annotation.Preload;
import cn.managame.data.annotation.Repository;
import cn.managame.data.mongo.annotation.Collection;
import cn.managame.data.mongo.annotation.Field;
import cn.managame.data.spi.EntityType;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.IndexOptions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Against a real MongoDB, skipped unless its address is given ({@code MANAGAME_DATA_MONGO_URI=mongodb://127.0.0.1:27017}).
 * The test creates a database of its own and drops it.
 */
@EnabledIfEnvironmentVariable(named = "MANAGAME_DATA_MONGO_URI", matches = ".+")
class MongoIntegrationTest {
    @Collection(name = "player")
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

    @Repository
    static final class Players extends SingleRepository<Long, Player> {}

    @Repository
    @Preload
    static final class AllPlayers extends SingleRepository<Long, Player> {}

    @Test
    void insertingAnExistingIdNeverReplacesADifferentDocument() {
        try (MongoClient client = MongoClients.create(System.getenv("MANAGAME_DATA_MONGO_URI"))) {
            var database = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            try (var data = GameData.builder().errorHandler(failure -> {}).repositories(new MongoEntityMapper(database), List.of(Players.class))
                    .flushInterval(Duration.ofHours(1)).build()) {
                var collection = database.getCollection("player");
                collection.insertOne(new Document("_id", 7L).append("name", "original"));
                var players = data.repository(Players.class);
                players.insert(new Player(7, "duplicate"));
                players.insert(new Player(8, "ok"));
                assertThrows(DataException.class, data::flush);
                assertThrows(IllegalStateException.class, () -> players.update(7L, p -> p.name = "bad"));
                assertThrows(IllegalStateException.class, () -> players.delete(7L));
                data.flush();
                assertEquals("original", collection.find(new Document("_id", 7L)).first().getString("name"));
                assertEquals("ok", collection.find(new Document("_id", 8L)).first().getString("name"));
            } finally {
                database.drop();
            }
        }
    }

    @Test
    void writesToMongo() {
        try (MongoClient client = MongoClients.create(System.getenv("MANAGAME_DATA_MONGO_URI"))) {
            MongoDatabase database = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            try (GameData data = GameData.builder().errorHandler(failure -> {}).repositories(new MongoEntityMapper(database), List.of(Players.class))
                    .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofNanos(1)).build()) {
                Players players = data.repository(Players.class);
                for (long id = 1; id <= 50; id++) players.insert(new Player(id, "p" + id));
                data.flush();
                players.update(7L, player -> player.items.put(5001, 3L));
                players.delete(8L);
                data.flush();
                assertEquals(Map.of(5001, 3L), players.get(7L).items);
                assertNull(players.get(8L));
                assertEquals(49, database.getCollection("player").countDocuments());
                try (GameData preloaded = GameData.builder().errorHandler(failure -> {}).repositories(new MongoEntityMapper(database), List.of(AllPlayers.class)).build()) {
                    assertEquals(49, preloaded.repository(AllPlayers.class).all().size());
                }
                players.update(9L, player -> player.level = 2);
                database.getCollection("player").deleteOne(new Document("_id", 9L));
                players.update(10L, player -> player.level = 2);
                assertThrows(DataException.class, data::flush, "an update of a document no longer stored fails, and is given up as the other is written");
                assertEquals(48, database.getCollection("player").countDocuments());
            } finally {
                database.drop();
            }
        }
    }

    @Collection(name = "item")
    static class Item {
        @Id long uid;
        @GroupKey long playerId;
        @MapKey int slot;
        int amount;

        Item() {}

        Item(long uid, long playerId, int slot) {
            this.uid = uid;
            this.playerId = playerId;
            this.slot = slot;
        }
    }

    @Repository
    static final class Items extends GroupRepository<Integer, Item> {}

    @Repository
    @Preload
    static final class AllItems extends GroupRepository<Integer, Item> {}

    @Test
    void preloadsWithoutIndexCommandsAndDeletesByOneIdOrSeveral() {
        var commands = new ArrayList<String>();
        record Delete(int limit, List<Long> ids) {}
        var deletes = new ArrayList<Delete>();
        var settings = MongoClientSettings.builder().applyConnectionString(new ConnectionString(System.getenv("MANAGAME_DATA_MONGO_URI")))
                .addCommandListener(new CommandListener() {
                    @Override public void commandStarted(CommandStartedEvent event) {
                        commands.add(event.getCommandName());
                        if (!event.getCommandName().equals("delete")) return;
                        var entry = event.getCommand().getArray("deletes").get(0).asDocument();
                        var id = entry.getDocument("q").get("_id");
                        var ids = id.isInt64() ? List.of(id.asInt64().getValue())
                                : id.asDocument().getArray("$in").stream().map(i -> i.asInt64().getValue()).sorted().toList();
                        deletes.add(new Delete(entry.getInt32("limit").getValue(), ids));
                    }
                }).build();
        try (var client = MongoClients.create(settings)) {
            var database = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            try (var data = GameData.builder().errorHandler(failure -> {}).repositories(new MongoEntityMapper(database), List.of(AllItems.class))
                    .flushInterval(Duration.ofMinutes(1)).build()) {
                assertEquals(1, commands.stream().filter("find"::equals).count());
                assertFalse(commands.contains("listIndexes"));
                assertFalse(commands.contains("createIndexes"));
                var items = data.repository(AllItems.class);
                var group = GroupKeys.of(7L);
                for (int i = 1; i <= 3; i++) items.insert(new Item(i, 7, i));
                data.flush();
                items.delete(items.get(group, 1));
                data.flush();
                items.deleteGroup(group);
                data.flush();
                assertEquals(List.of(new Delete(1, List.of(1L)), new Delete(0, List.of(2L, 3L))), deletes);
                assertEquals(0, database.getCollection("item").countDocuments());
            } finally {
                database.drop();
            }
        }
    }

    private static Map<Integer, Item> storedItems(MongoDatabase database, GroupKeys group) {
        try (GameData reader = GameData.builder().errorHandler(failure -> {})
                .repositories(new MongoEntityMapper(database), List.of(Items.class)).build()) {
            return reader.repository(Items.class).getGroup(group);
        }
    }

    @Test
    void aReplacementUsesTheRecordedGroupAndSlotWhileTheCallbackIsRunning() {
        try (MongoClient client = MongoClients.create(System.getenv("MANAGAME_DATA_MONGO_URI"))) {
            MongoDatabase database = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            try (var data = GameData.builder().errorHandler(failure -> {}).repositories(new MongoEntityMapper(database), List.of(Items.class))
                    .flushInterval(Duration.ofMinutes(1)).build()) {
                var items = data.repository(Items.class);
                var group = GroupKeys.of(10L);
                items.insert(new Item(1, 10, 20));
                assertThrows(IllegalArgumentException.class, () -> items.update(group, 20, item -> {
                    item.playerId = 33;
                    item.slot = 44;
                    item.uid = 99;
                    assertTimeoutPreemptively(Duration.ofSeconds(5), data::flush);
                }));
                var stored = storedItems(database, group);
                assertEquals(Set.of(20), stored.keySet());
                assertEquals(1L, stored.get(20).uid);
            } finally {
                database.drop();
            }
        }
    }

    @Test
    void indexesOnlyGroupFieldsAndSwapsSlotsWithoutTransactions() {
        try (MongoClient client = MongoClients.create(System.getenv("MANAGAME_DATA_MONGO_URI"))) {
            MongoDatabase database = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            try {
                GameData.builder().errorHandler(failure -> {})
                        .repositories(MongoEntityMapper.builder(database).createMissing(false).build(), List.of(Items.class)).build().close();
                assertEquals(0, database.getCollection("item").listIndexes().into(new ArrayList<>()).size(), "told to create nothing");

                try (GameData data = GameData.builder().errorHandler(failure -> {}).repositories(new MongoEntityMapper(database), List.of(Items.class))
                        .batchSize(1).flushInterval(Duration.ofMinutes(1)).build()) {
                    Items items = data.repository(Items.class);
                    items.insert(new Item(1, 100, 0));
                    items.insert(new Item(2, 100, 1));
                    data.flush();
                    GroupKeys group = GroupKeys.of(100L);
                    items.delete(items.get(group, 0));
                    items.delete(items.get(group, 1));
                    items.insert(new Item(1, 100, 1));
                    items.insert(new Item(2, 100, 0));
                    data.flush();
                    var stored = storedItems(database, group);
                    assertEquals(2L, stored.get(0).uid);
                    assertEquals(1L, stored.get(1).uid);
                    assertThrows(IllegalStateException.class, () -> items.insert(new Item(3, 100, 1)));
                }
                List<Document> indexes = database.getCollection("item").listIndexes().into(new ArrayList<>());
                assertEquals(2, indexes.size());
                Document groupIndex = indexes.stream().filter(index -> !"_id_".equals(index.get("name"))).findFirst().orElseThrow();
                assertEquals(new Document("player_id", 1), groupIndex.get("key"));
                assertFalse(Boolean.TRUE.equals(groupIndex.get("unique")));
                database.getCollection("item").insertOne(new Document("_id", 3L).append("player_id", 100L).append("slot", 1));

                GameData.builder().errorHandler(failure -> {}).repositories(new MongoEntityMapper(database), List.of(Items.class)).build().close();
                assertEquals(indexes.size(), database.getCollection("item").listIndexes().into(new ArrayList<>()).size(), "made once");
            } finally {
                database.drop();
            }
        }
    }

    @Collection(name = "bag")
    static class Bag {
        @Id long uid;
        @GroupKey(order = 2) long ownerId;
        @GroupKey(order = 1) @Field(name = "zone_id") int zone;
        @MapKey int slot;
    }

    @Test
    void indexesAllGroupFieldsInOrderWhenAnExistingIndexIsPartial() {
        try (MongoClient client = MongoClients.create(System.getenv("MANAGAME_DATA_MONGO_URI"))) {
            MongoDatabase database = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            try {
                var bags = database.getCollection("bag");
                bags.createIndex(new Document("zone_id", 1).append("owner_id", 1),
                        new IndexOptions().partialFilterExpression(new Document("slot", 1)));
                new MongoEntityMapper(database).prepare(EntityType.of(Bag.class));
                List<Document> indexes = bags.listIndexes().into(new ArrayList<>());
                assertEquals(3, indexes.size());
                Document groupIndex = indexes.stream().filter(index -> !"_id_".equals(index.get("name"))
                        && !index.containsKey("partialFilterExpression")).findFirst().orElseThrow();
                assertEquals(List.of("zone_id", "owner_id"), List.copyOf(groupIndex.get("key", Document.class).keySet()));
                assertFalse(Boolean.TRUE.equals(groupIndex.get("unique")));
            } finally {
                database.drop();
            }
        }
    }

    private static void createUniqueSlotIndex(MongoDatabase database) {
        database.getCollection("item").createIndex(new Document("player_id", 1).append("slot", 1), new IndexOptions().unique(true));
    }

    @Test
    void anOrderedInsertReplaysOnlyTheUnconfirmedSuffix() {
        AtomicInteger inserts = new AtomicInteger();
        Item first = new Item(4, 100, 3), last = new Item(6, 100, 5);
        var settings = MongoClientSettings.builder().applyConnectionString(new ConnectionString(System.getenv("MANAGAME_DATA_MONGO_URI")))
                .addCommandListener(new CommandListener() {
                    @Override public void commandStarted(CommandStartedEvent event) {
                        if (!event.getCommandName().equals("insert")) return;
                        inserts.incrementAndGet();
                        if (event.getCommand().getArray("documents").size() == 3) {
                            first.amount++;
                            last.amount++;
                        }
                    }
                }).build();
        try (MongoClient client = MongoClients.create(settings)) {
            MongoDatabase db = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            createUniqueSlotIndex(db);
            var mapper = new MongoEntityMapper(db);
            List<Object> rejected = new ArrayList<>();
            try (GameData data = GameData.builder().repositories(mapper, List.of(Items.class))
                    .errorHandler(failure -> rejected.add(failure.value())).flushInterval(Duration.ofMinutes(1)).build()) {
                assertEquals(2, db.getCollection("item").listIndexes().into(new ArrayList<>()).size(), "reuse the existing index");
                Items items = data.repository(Items.class);
                items.insert(new Item(1, 100, 1));
                items.insert(new Item(2, 200, 1));
                data.flush();
                items.delete(items.get(GroupKeys.of(100L), 1));
                items.delete(items.get(GroupKeys.of(200L), 1));
                items.insert(new Item(1, 100, 2));
                items.insert(new Item(2, 200, 2));
                data.flush();

                // A conflicting slot in the middle of an ordered bulk leaves an already written prefix.
                var collection = db.getCollection("item");
                collection.insertOne(new Document("_id", 9L).append("player_id", 100L).append("slot", 4));
                inserts.set(0);
                Item conflict = new Item(5, 100, 4);
                items.insert(first);
                items.insert(conflict);
                items.insert(last);
                assertThrows(DataException.class, data::flush);
                assertEquals(3, inserts.get(), "one batch, the conflicting document, then the remaining one");
                assertEquals(List.of(conflict), rejected);
                assertEquals(0, data.stats().entities().getFirst().waiting());
                assertEquals(5, collection.countDocuments());
                var stored = storedItems(db, GroupKeys.of(100L));
                assertEquals(9L, stored.get(4).uid);
                assertEquals(4L, stored.get(3).uid);
                assertEquals(6L, stored.get(5).uid);
                assertEquals(0, stored.get(3).amount);
                assertEquals(0, stored.get(5).amount);
                assertEquals(1, first.amount);
                items.update(first);
                items.update(last);
                data.flush();
                assertEquals(1, storedItems(db, GroupKeys.of(100L)).get(3).amount);
            } finally {
                db.drop();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void aCustomUniqueIndexRejectsSwapsEvenInOneBatch(int batchSize) {
        try (MongoClient client = MongoClients.create(System.getenv("MANAGAME_DATA_MONGO_URI"))) {
            MongoDatabase database = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            createUniqueSlotIndex(database);
            MongoEntityMapper mapper = new MongoEntityMapper(database);
            List<Object> rejected = new ArrayList<>();
            try (GameData data = GameData.builder().repositories(mapper, List.of(Items.class)).errorHandler(failure -> rejected.add(failure.value()))
                    .batchSize(batchSize).flushInterval(Duration.ofMinutes(1)).shutdownTimeout(Duration.ofMillis(100)).build()) {
                Items items = data.repository(Items.class);
                GroupKeys group = GroupKeys.of(100L);
                items.insert(new Item(1, 100, 0));
                items.insert(new Item(2, 100, 1));
                items.insert(new Item(3, 100, 2));
                data.flush();
                items.delete(items.get(group, 0));
                items.delete(items.get(group, 1));
                items.insert(new Item(1, 100, 1));
                items.insert(new Item(2, 100, 0));
                assertThrows(DataException.class, data::flush);
                assertEquals(2, rejected.size());
                var stored = storedItems(database, group);
                assertEquals(1, stored.get(0).uid);
                assertEquals(2, stored.get(1).uid);
                assertEquals(3, stored.get(2).uid);
            } finally {
                database.drop();
            }
        }
    }
}
