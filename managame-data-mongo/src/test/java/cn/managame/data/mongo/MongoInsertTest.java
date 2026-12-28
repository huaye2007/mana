package cn.managame.data.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.managame.data.DataException;
import cn.managame.data.DataFailure;
import cn.managame.data.GameData;
import cn.managame.data.mongo.MongoIntegrationTest.Player;
import cn.managame.data.mongo.MongoIntegrationTest.Players;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import com.mongodb.WriteConcern;
import com.mongodb.bulk.BulkWriteError;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.bson.BsonDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Drive the real mapper through a timeout and a partial ordered insert without a server. */
class MongoInsertTest {
    @Test
    void refusesUnacknowledgedWritesBeforeAccessingAnyCollection() {
        var database = proxy(MongoDatabase.class, (p, method, args) -> switch (method.getName()) {
            case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
            case "getWriteConcern" -> WriteConcern.UNACKNOWLEDGED;
            default -> throw new AssertionError(method);
        });
        assertThrows(IllegalArgumentException.class, () -> new MongoEntityMapper(database));
        assertThrows(IllegalArgumentException.class, () -> MongoEntityMapper.builder(database).createMissing(false).build());
    }

    @Test
    void aRetryAndASplitReuseTheOriginalDocumentsAndSkipConfirmedRows() {
        var attempts = new ArrayList<List<?>>();
        var failures = new ArrayList<DataFailure>();
        var players = new ArrayList<Player>();
        var collection = proxy(MongoCollection.class, (p, method, args) -> {
            if (method.getName().equals("find")) return proxy(FindIterable.class, (q, m, a) -> null);
            if (!method.getName().equals("insertMany")) throw new AssertionError(method);
            List<?> documents = (List<?>) args[0];
            attempts.add(documents);
            if (attempts.size() == 1) {
                for (Player player : players) player.level++;
                throw new MongoTimeoutException("retry the original batch");
            }
            int inserted = documents.size() - 1;
            var result = BulkWriteResult.acknowledged(inserted, 0, 0, 0, List.of(), List.of());
            var error = new BulkWriteError(121, "last row rejected", new BsonDocument(), inserted);
            throw new MongoBulkWriteException(result, List.of(error), null, new ServerAddress(), Set.of());
        });
        try (var data = game(collection, failures)) {
            var repo = data.repository(Players.class);
            for (int i = 1; i <= 500; i++) {
                var player = new Player(i, "p" + i);
                players.add(player);
                repo.insert(player);
            }
            assertThrows(DataException.class, data::flush);
            assertEquals(List.of(500, 500, 1), attempts.stream().map(List::size).toList());
            assertSame(attempts.getFirst(), attempts.get(1));
            assertSame(attempts.getFirst().getLast(), attempts.getLast().getFirst());
            assertEquals(1, failures.size());
            assertInstanceOf(MongoBulkWriteException.class, failures.getFirst().cause());
            var stats = data.stats().entities().getFirst();
            assertEquals(499, stats.written());
            assertEquals(1, stats.dropped());
            assertEquals(0, stats.waiting());
        }
    }

    private enum Duplicate { DIFFERENT, ABSENT, UNREADABLE, IDENTICAL_AFTER_TIMEOUT, INSERT_RETRIED }

    @ParameterizedTest
    @EnumSource(Duplicate.class)
    void checksADuplicateOnceAndOnlyRetriesTheUnconfirmedStep(Duplicate scenario) {
        var attempts = new ArrayList<BsonDocument>();
        var reads = new ArrayList<BsonDocument>();
        var failures = new ArrayList<DataFailure>();
        var player = new Player(7, "new");
        var collection = proxy(MongoCollection.class, (p, method, args) -> switch (method.getName()) {
            case "insertMany" -> {
                attempts.add((BsonDocument) ((List<?>) args[0]).getFirst());
                if (scenario == Duplicate.INSERT_RETRIED && attempts.size() == 1) throw new MongoTimeoutException("insert");
                var result = BulkWriteResult.acknowledged(0, 0, 0, 0, List.of(), List.of());
                var error = new BulkWriteError(11000, "duplicate", new BsonDocument(), 0);
                throw new MongoBulkWriteException(result, List.of(error), null, new ServerAddress(), Set.of());
            }
            case "find" -> proxy(FindIterable.class, (q, m, a) -> {
                reads.add((BsonDocument) args[0]);
                if (scenario == Duplicate.IDENTICAL_AFTER_TIMEOUT && reads.size() == 1) {
                    player.level++;
                    throw new MongoTimeoutException("check");
                }
                return switch (scenario) {
                    case DIFFERENT -> BsonDocument.parse("{_id: 7, name: 'old'}");
                    case ABSENT -> null;
                    case IDENTICAL_AFTER_TIMEOUT -> attempts.getFirst().clone();
                    case UNREADABLE, INSERT_RETRIED -> throw new MongoTimeoutException("check");
                };
            });
            case "deleteOne" -> null;
            default -> throw new AssertionError(method);
        });
        try (var data = game(collection, failures)) {
            var repo = data.repository(Players.class);
            repo.insert(player);
            if (scenario == Duplicate.IDENTICAL_AFTER_TIMEOUT) {
                data.flush();
                assertEquals(0, failures.size());
                assertEquals(1, data.stats().entities().getFirst().written());
            } else {
                assertThrows(DataException.class, data::flush);
                assertEquals(1, failures.size());
                Throwable failure = failures.getFirst().cause();
                if (scenario == Duplicate.UNREADABLE || scenario == Duplicate.INSERT_RETRIED)
                    assertInstanceOf(MongoTimeoutException.class, failure);
                else assertInstanceOf(MongoBulkWriteException.class, failure);
                if (scenario == Duplicate.ABSENT) repo.delete(7L);
                else {
                    assertThrows(IllegalStateException.class, () -> repo.update(7L, row -> row.level++));
                    assertThrows(IllegalStateException.class, () -> repo.delete(7L));
                    assertEquals(0, player.level);
                }
                data.flush();
            }
            assertEquals(scenario == Duplicate.INSERT_RETRIED ? 2 : 1, attempts.size());
            assertEquals(scenario == Duplicate.UNREADABLE || scenario == Duplicate.IDENTICAL_AFTER_TIMEOUT ? 2 : 1, reads.size());
            for (BsonDocument filter : reads) assertEquals(new BsonDocument("_id", attempts.getFirst().get("_id")), filter);
        }
    }

    private static GameData game(MongoCollection<?> collection, List<DataFailure> failures) {
        var database = proxy(MongoDatabase.class, (p, method, args) -> switch (method.getName()) {
            case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
            case "getWriteConcern" -> WriteConcern.ACKNOWLEDGED;
            case "getCollection" -> collection;
            default -> throw new AssertionError(method);
        });
        return GameData.builder().repositories(new MongoEntityMapper(database), List.of(Players.class))
                .flushInterval(Duration.ofHours(1)).errorHandler(failures::add).build();
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
