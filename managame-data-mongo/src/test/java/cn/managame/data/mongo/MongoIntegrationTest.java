package cn.managame.data.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import cn.managame.data.DataException;
import cn.managame.data.DataOperation;
import cn.managame.data.GameData;
import cn.managame.data.GroupKeys;
import cn.managame.data.GroupRepository;
import cn.managame.data.SingleRepository;
import cn.managame.data.annotation.GroupKey;
import cn.managame.data.annotation.Id;
import cn.managame.data.annotation.MapKey;
import cn.managame.data.mongo.annotation.Collection;
import cn.managame.data.mongo.annotation.Field;
import cn.managame.data.spi.Change;
import cn.managame.data.spi.EntityType;
import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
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

    static final class Players extends SingleRepository<Long, Player> {}

    @Test
    void writesToMongo() {
        try (MongoClient client = MongoClients.create(System.getenv("MANAGAME_DATA_MONGO_URI"))) {
            MongoDatabase database = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            try (GameData data = GameData.builder().errorHandler(failure -> {}).repositories(new MongoEntityMapper(database), List.of(Players.class))
                    .flushInterval(Duration.ofMinutes(1)).build()) {
                Players players = data.repository(Players.class);
                for (long id = 1; id <= 50; id++) players.insert(new Player(id, "p" + id));
                data.flush();
                players.update(7L, player -> player.items.put(5001, 3L));
                players.delete(8L);
                data.flush();
                players.evict(7L);
                assertEquals(Map.of(5001, 3L), players.get(7L).items);
                assertNull(players.get(8L));
                for (long id = 10; id <= 20; id++) players.evict(id);
                assertEquals(List.of(10L, 12L, 14L), List.copyOf(players.getAll(List.of(10L, 12L, 99L, 14L)).keySet()));
                assertEquals(49, database.getCollection("player").countDocuments());
                players.evict(7L);
                players.evict(50L);
                List<Long> ids = new ArrayList<>();
                for (long id = 100; id < 1200; id++) ids.add(id);
                ids.add(7L);
                ids.add(50L);
                assertEquals(List.of(7L, 50L), List.copyOf(players.getAll(ids).keySet()));
                try (GameData preloaded = GameData.builder().errorHandler(failure -> {}).preloadedRepositories(new MongoEntityMapper(database), List.of(Players.class)).build()) {
                    assertEquals(49, preloaded.repository(Players.class).all().size());
                }
                database.getCollection("player").deleteOne(new Document("_id", 9L));
                players.update(9L, player -> player.level = 2);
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

        Item() {}

        Item(long uid, long playerId, int slot) {
            this.uid = uid;
            this.playerId = playerId;
            this.slot = slot;
        }
    }

    static final class Items extends GroupRepository<Integer, Item> {}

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
                    items.evict(group);
                    assertEquals(2L, items.get(group, 0).uid);
                    assertEquals(1L, items.get(group, 1).uid);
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

    private record Replacement(Object id, Object entity) implements Change {}

    @Test
    void independentGroupsUseBulkWritesAndAPartialBatchCanBeReplayed() {
        AtomicInteger transactions = new AtomicInteger();
        var settings = MongoClientSettings.builder().applyConnectionString(new ConnectionString(System.getenv("MANAGAME_DATA_MONGO_URI")))
                .addCommandListener(new CommandListener() {
                    @Override public void commandStarted(CommandStartedEvent event) {
                        if (event.getCommand().containsKey("startTransaction")) transactions.incrementAndGet();
                    }
                }).build();
        try (MongoClient client = MongoClients.create(settings)) {
            MongoDatabase db = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            createUniqueSlotIndex(db);
            var mapper = MongoEntityMapper.builder(db).transactions(client).build();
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
                assertEquals(0, transactions.get());

                // A conflicting slot in the middle of an ordered bulk leaves an already written prefix.
                var collection = db.getCollection("item");
                collection.insertOne(new Document("_id", 9L).append("player_id", 100L).append("slot", 4));
                Item conflict = new Item(4, 100, 4);
                items.insert(new Item(3, 100, 3));
                items.insert(conflict);
                items.insert(new Item(5, 100, 5));
                assertThrows(DataException.class, data::flush);
                assertEquals(List.of(conflict), rejected);
                assertEquals(0, data.stats().entities().getFirst().waiting());
                assertEquals(5, collection.countDocuments());
                items.evict(GroupKeys.of(100L));
                assertEquals(9L, items.get(GroupKeys.of(100L), 4).uid);
                assertEquals(3L, items.get(GroupKeys.of(100L), 3).uid);
                assertEquals(5L, items.get(GroupKeys.of(100L), 5).uid);
            } finally {
                db.drop();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void transactionsDoNotSpanBatchesAndRollBackConflicts(int batchSize) {
        try (MongoClient client = MongoClients.create(System.getenv("MANAGAME_DATA_MONGO_URI"))) {
            Document hello = client.getDatabase("admin").runCommand(new Document("hello", 1));
            assumeTrue(hello.containsKey("setName") || "isdbgrid".equals(hello.getString("msg")));
            MongoDatabase database = client.getDatabase("managame_it_" + UUID.randomUUID().toString().replace("-", ""));
            createUniqueSlotIndex(database);
            MongoEntityMapper mapper = MongoEntityMapper.builder(database).transactions(client).build();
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
                if (batchSize == 1) {
                    assertThrows(DataException.class, data::flush);
                    assertEquals(2, rejected.size());
                    items.evict(group);
                    assertEquals(1, items.get(group, 0).uid);
                    assertEquals(2, items.get(group, 1).uid);
                    return;
                }
                data.flush();
                items.evict(group);
                assertEquals(2, items.get(group, 0).uid);
                assertEquals(1, items.get(group, 1).uid);

                EntityType type = EntityType.of(Item.class);
                mapper.prepare(type);
                assertThrows(MongoException.class, () -> mapper.write(type, DataOperation.DELETE_INSERT, List.of(
                        new Replacement(1L, new Item(1, 100, 0)), new Replacement(2L, new Item(2, 100, 2)))));
                items.evict(group);
                assertEquals(2, items.get(group, 0).uid);
                assertEquals(1, items.get(group, 1).uid);
                assertEquals(3, items.get(group, 2).uid);
            } finally {
                database.drop();
            }
        }
    }
}
