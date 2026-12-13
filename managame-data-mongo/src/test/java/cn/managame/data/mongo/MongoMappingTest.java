package cn.managame.data.mongo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.annotation.Id;
import cn.managame.data.mongo.annotation.Collection;
import cn.managame.data.mongo.annotation.Field;
import cn.managame.data.spi.EntityType;
import cn.managame.data.spi.UnknownWriteResultException;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.MongoServerUnavailableException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.bulk.WriteConcernError;
import com.mongodb.client.ClientSession;
import java.lang.reflect.Proxy;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.bson.BsonDocument;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonInt64;
import org.bson.BsonReader;
import org.bson.BsonString;
import org.bson.BsonWriter;
import org.bson.codecs.Codec;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.EncoderContext;
import org.bson.codecs.configuration.CodecRegistries;
import org.junit.jupiter.api.Test;

/** How entities become documents and back, without a server. */
class MongoMappingTest {
    private final MongoEntityMapper mapper = new MongoEntityMapper(null, MongoClientSettings.getDefaultCodecRegistry());

    @Collection(name = "hero")
    static class Hero {
        @Id long id;
        @Field(name = "nick") String name;
        byte rank;
        short tier;
        float speed;
        char grade;
        byte[] avatar;
        Map<Integer, Long> skills = new ConcurrentHashMap<>();
        List<String> titles = new CopyOnWriteArrayList<>();
    }

    static class Unnamed {
        @Id long id;
    }

    @Test
    void mapsEveryFieldAndKeepsInitializedCollections() {
        EntityType type = EntityType.of(Hero.class);
        mapper.prepare(type);
        Hero hero = new Hero();
        hero.id = 7;
        hero.name = "kay";
        hero.rank = 3;
        hero.tier = 300;
        hero.speed = 1.5f;
        hero.grade = 'A';
        hero.avatar = new byte[] {1, 2};
        hero.skills.put(11, 2L);
        hero.titles.add("first");

        BsonDocument document = mapper.encode(type, hero);
        assertEquals(7L, document.getInt64("_id").getValue());
        assertEquals("kay", document.getString("nick").getValue());
        assertEquals(2L, document.getDocument("skills").getInt64("11").getValue());

        Hero back = (Hero) mapper.decode(type, document);
        assertEquals(7, back.id);
        assertEquals("kay", back.name);
        assertEquals(3, back.rank);
        assertEquals(300, back.tier);
        assertEquals(1.5f, back.speed);
        assertEquals('A', back.grade);
        assertArrayEquals(new byte[] {1, 2}, back.avatar);
        assertEquals(Map.of(11, 2L), back.skills);
        assertInstanceOf(ConcurrentHashMap.class, back.skills);
        assertEquals(List.of("first"), back.titles);
        assertInstanceOf(CopyOnWriteArrayList.class, back.titles);
    }

    @Test
    void readsAValueStoredAsAnotherTypeAsTheDriverDoes() {
        EntityType type = EntityType.of(Hero.class);
        mapper.prepare(type);
        // Written when the id was an int and the skill levels were ints: both fields are longs now.
        BsonDocument stored = new BsonDocument("_id", new BsonInt32(7)).append("skills", new BsonDocument("11", new BsonInt32(2)));
        Hero back = (Hero) mapper.decode(type, stored);
        assertEquals(7L, back.id);
        assertEquals(Map.of(11, 2L), back.skills);
        assertThrows(IllegalArgumentException.class, () -> mapper.decode(type, new BsonDocument("_id", new BsonString("seven"))));
    }

    /** A codec an application registered for a class the driver has one for: names are stored in capitals. */
    static final class CapitalNames implements Codec<String> {
        @Override public void encode(BsonWriter writer, String value, EncoderContext context) { writer.writeString(value.toUpperCase(Locale.ROOT)); }
        @Override public String decode(BsonReader reader, DecoderContext context) { return reader.readString().toLowerCase(Locale.ROOT); }
        @Override public Class<String> getEncoderClass() { return String.class; }
    }

    @Test
    void asksTheCodecAnApplicationRegisteredForAClass() {
        MongoEntityMapper ownCodec = new MongoEntityMapper(null, CodecRegistries.fromRegistries(
                CodecRegistries.fromCodecs(new CapitalNames()), MongoClientSettings.getDefaultCodecRegistry()));
        EntityType type = EntityType.of(Hero.class);
        ownCodec.prepare(type);
        Hero hero = new Hero();
        hero.name = "kay";
        hero.titles.add("first");
        BsonDocument document = ownCodec.encode(type, hero);
        assertEquals("KAY", document.getString("nick").getValue());
        assertEquals("FIRST", document.getArray("titles").get(0).asString().getValue(), "an element of a collection too");
        Hero back = (Hero) ownCodec.decode(type, document);
        assertEquals("kay", back.name);
        assertEquals(List.of("first"), back.titles);
    }

    @Test
    void refusesAClassWithoutCollection() {
        assertThrows(IllegalArgumentException.class, () -> mapper.prepare(EntityType.of(Unnamed.class)));
    }

    @Test
    void refusesOutOfRangeAndFractionalIntegers() {
        EntityType type = EntityType.of(Hero.class);
        mapper.prepare(type);
        for (String field : List.of("rank", "tier")) {
            int max = field.equals("rank") ? Byte.MAX_VALUE : Short.MAX_VALUE;
            assertThrows(IllegalArgumentException.class, () -> mapper.decode(type, new BsonDocument(field, new BsonInt32(max + 1))));
            assertThrows(IllegalArgumentException.class, () -> mapper.decode(type, new BsonDocument(field, new BsonInt32(-max - 2))));
            assertThrows(IllegalArgumentException.class, () -> mapper.decode(type, new BsonDocument(field, new BsonDouble(1.5))));
            assertThrows(IllegalArgumentException.class, () -> mapper.decode(type, new BsonDocument(field, new BsonInt64(1L << 35))));
        }
    }

    @Test
    void retriesWriteConcernTimeoutsAndLabelledErrorsAsAWhole() {
        MongoException transientFailure = new MongoException("primary changing");
        transientFailure.addLabel("RetryableWriteError");
        assertTrue(mapper.isRetryable(new IllegalStateException(transientFailure)));
        var timeout = new WriteConcernError(64, "WriteConcernFailed", "timeout", BsonDocument.parse("{wtimeout:true}"));
        var result = BulkWriteResult.acknowledged(0, 0, 0, 0, List.of(), List.of());
        assertTrue(mapper.isRetryable(new MongoBulkWriteException(result, List.of(), timeout, new ServerAddress(), Set.of())));
        assertFalse(mapper.isRetryable(new MongoException(11000, "duplicate key")));
        var wrapped = new IllegalStateException();
        wrapped.addSuppressed(new MongoTimeoutException("no primary"));
        assertTrue(mapper.isRetryable(wrapped));
        assertTrue(mapper.isRetryable(new MongoServerUnavailableException("server away")));
        MongoException commit = new MongoException("uncertain commit");
        commit.addLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);
        assertFalse(mapper.isRetryable(commit));
    }

    @Test
    void anUnknownCommitIsRetriedOnceOnTheSameSession() {
        for (int failures : List.of(1, 2)) {
            int[] commits = {0};
            ClientSession session = (ClientSession) Proxy.newProxyInstance(ClientSession.class.getClassLoader(),
                    new Class<?>[] {ClientSession.class}, (proxy, method, args) -> {
                        assertEquals("commitTransaction", method.getName());
                        if (++commits[0] <= failures) {
                            MongoException failure = new MongoException("lost commit reply");
                            failure.addLabel(MongoException.UNKNOWN_TRANSACTION_COMMIT_RESULT_LABEL);
                            throw failure;
                        }
                        return null;
                    });
            if (failures == 1) MongoEntityMapper.commit(session);
            else assertThrows(UnknownWriteResultException.class, () -> MongoEntityMapper.commit(session));
            assertEquals(2, commits[0]);
        }
    }
}
