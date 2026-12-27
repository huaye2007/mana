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

/** Drive the real mapper through a timeout and a partial ordered insert without a server. */
class MongoInsertTest {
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
        var database = proxy(MongoDatabase.class, (p, method, args) -> switch (method.getName()) {
            case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
            case "getCollection" -> collection;
            default -> throw new AssertionError(method);
        });
        try (var data = GameData.builder().repositories(new MongoEntityMapper(database), List.of(Players.class))
                .flushInterval(Duration.ofHours(1)).errorHandler(failures::add).build()) {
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

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
