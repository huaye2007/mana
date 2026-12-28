package cn.managame.data.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.managame.data.GroupKeys;
import cn.managame.data.spi.EntityType;
import com.mongodb.MongoClientSettings;
import com.mongodb.WriteConcern;
import com.mongodb.client.FindIterable;
import com.mongodb.client.ListIndexesIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.bson.BsonDocument;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MongoCursorTest {
    private final List<String> closed = new ArrayList<>();

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void closesIndexesOnEarlyReturnAndRowsOnDecodeFailure(boolean group) {
        var indexes = proxy(ListIndexesIterable.class, (p, m, args) -> cursor("indexes",
                BsonDocument.parse("{key: {player_id: 1}}"), new BsonDocument()));
        var rows = proxy(FindIterable.class, (p, m, args) -> cursor("rows",
                BsonDocument.parse("{_id: 1, player_id: 7, slot: 0}"), new BsonDocument(), new BsonDocument()));
        var collection = proxy(MongoCollection.class, (p, m, args) -> switch (m.getName()) {
            case "listIndexes" -> indexes;
            case "find" -> rows;
            default -> throw new AssertionError(m);
        });
        var database = proxy(MongoDatabase.class, (p, m, args) -> switch (m.getName()) {
            case "getWriteConcern" -> WriteConcern.ACKNOWLEDGED;
            case "getCollection" -> collection;
            case "getCodecRegistry" -> MongoClientSettings.getDefaultCodecRegistry();
            default -> throw new AssertionError(m);
        });
        var mapper = new MongoEntityMapper(database);
        var type = EntityType.of(MongoIntegrationTest.Item.class);
        mapper.prepare(type);
        assertEquals(List.of("indexes"), closed);
        if (group) assertThrows(IllegalArgumentException.class, () -> mapper.loadGroup(type, GroupKeys.of(7L)));
        else assertThrows(IllegalArgumentException.class, () -> mapper.loadTable(type));
        assertEquals(List.of("indexes", "rows"), closed);
    }

    private MongoCursor<?> cursor(String name, BsonDocument... documents) {
        var it = List.of(documents).iterator();
        return proxy(MongoCursor.class, (p, m, args) -> switch (m.getName()) {
            case "hasNext" -> it.hasNext();
            case "next" -> it.next();
            case "close" -> {
                closed.add(name);
                yield null;
            }
            default -> throw new AssertionError(m);
        });
    }

    private static <T> T proxy(Class<T> type, InvocationHandler handler) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler));
    }
}
