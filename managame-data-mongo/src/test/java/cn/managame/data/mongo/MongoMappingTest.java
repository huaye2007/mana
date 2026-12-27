package cn.managame.data.mongo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.GroupKeys;
import cn.managame.data.annotation.GroupKey;
import cn.managame.data.annotation.Id;
import cn.managame.data.annotation.MapKey;
import cn.managame.data.mongo.annotation.Collection;
import cn.managame.data.mongo.annotation.Field;
import cn.managame.data.spi.EntityType;
import com.mongodb.MongoBulkWriteException;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoException;
import com.mongodb.MongoServerUnavailableException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import com.mongodb.bulk.BulkWriteResult;
import com.mongodb.bulk.WriteConcernError;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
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

    @Collection(name = "dynamic")
    static class Dynamic {
        @Id long id;
        Map<String, Object> values = new ConcurrentHashMap<>();
    }

    @Test
    void rejectsDynamicValuesWhilePreparingTheMapping() {
        var type = EntityType.of(Dynamic.class);
        assertThrows(IllegalArgumentException.class, () -> mapper.prepare(type));
    }

    @Collection(name = "scores")
    static class SortedScores {
        @Id long id = 1;
        Set<BigDecimal> values = new ConcurrentSkipListSet<>(Comparator.comparing(BigDecimal::toPlainString));
    }

    @Test
    void onlyTheEntityComparatorDecidesWhichScoresAreDistinct() {
        var type = EntityType.of(SortedScores.class);
        mapper.prepare(type);
        var scores = new SortedScores();
        var values = List.of(new BigDecimal("1.0"), new BigDecimal("1.00"));
        scores.values.addAll(values);
        var loaded = (SortedScores) mapper.decode(type, mapper.encode(type, scores));
        assertEquals(values, List.copyOf(loaded.values));
    }

    @Collection(name = "inventory")
    static class Item {
        @Id long id;
        @GroupKey long owner;
        @MapKey Integer slot = 5;
        int amount = 9;
    }

    @Test
    void missingKeysAreDifferentFromExplicitZeroAndOrdinaryDefaults() {
        var type = EntityType.of(Item.class);
        mapper.prepare(type);
        for (String json : List.of("{_id:1,slot:5}", "{_id:1,owner:0}", "{_id:1,owner:0,slot:null}", "{_id:1,owner:null,slot:5}"))
            assertThrows(IllegalArgumentException.class, () -> mapper.decode(type, BsonDocument.parse(json)), json);
        var row = (Item) mapper.decode(type, BsonDocument.parse("{_id:1,owner:0,slot:0}"));
        assertEquals(0, row.owner);
        assertEquals(0, row.slot);
        assertEquals(9, row.amount);
        row.slot = null;
        assertThrows(IllegalArgumentException.class, () -> mapper.encode(type, row));
        assertThrows(IllegalArgumentException.class, () -> mapper.loadGroup(type, GroupKeys.of(1)));
        assertThrows(IllegalArgumentException.class, () -> mapper.loadGroup(type, GroupKeys.of(1L, 2L)));
    }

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

    @Test
    void replacingTheArrayKeepsTheOriginalDocumentForRetry() {
        var type = EntityType.of(Hero.class);
        mapper.prepare(type);
        var hero = new Hero();
        hero.id = 1;
        hero.avatar = new byte[]{1};
        var original = mapper.encode(type, hero);
        hero.avatar = new byte[]{2};
        assertArrayEquals(new byte[]{1}, original.getBinary("avatar").getData());
        assertArrayEquals(new byte[]{2}, mapper.encode(type, hero).getBinary("avatar").getData());
    }

    @Collection(name = "events")
    static class Events {
        @Id long id = 1;
        ConcurrentLinkedQueue<Integer> values = new ConcurrentLinkedQueue<>();
    }

    @Test
    void encodesQueuesWithoutCountingThemFirst() {
        var type = EntityType.of(Events.class);
        mapper.prepare(type);
        var events = new Events();
        events.values = new ConcurrentLinkedQueue<>() {
            @Override public int size() { throw new AssertionError("walked the queue to count it"); }
        };
        events.values.addAll(List.of(5, 3, 7));
        var copy = (Events) mapper.decode(type, mapper.encode(type, events));
        assertEquals(List.of(5, 3, 7), List.copyOf(copy.values));
    }

    static class Unnamed {
        @Id long id;
    }

    @Test
    void restoresLargeListsAndConcurrentMapInterfaces() {
        EntityType type = EntityType.of(Online.class);
        mapper.prepare(type);
        Online source = new Online();
        source.id = 1;
        source.scores = new ConcurrentHashMap<>(Map.of("ann", 7));
        source.titles.addAll(Collections.nCopies(1000, "title"));
        source.titles.add(null);
        source.badges.addAll(List.of("one", "two"));
        Online copy = (Online) mapper.decode(type, mapper.encode(type, source));
        assertInstanceOf(ConcurrentHashMap.class, copy.scores);
        assertEquals(source.scores, copy.scores);
        assertInstanceOf(CopyOnWriteArrayList.class, copy.titles);
        assertEquals(source.titles, copy.titles);
        assertInstanceOf(CopyOnWriteArraySet.class, copy.badges);
        assertEquals(source.badges, copy.badges);
    }

    @Collection(name = "online")
    static class Online {
        @Id long id;
        ConcurrentMap<String, Integer> scores = new ConcurrentHashMap<>();
        Map<String, List<Long>> rewards = new ConcurrentHashMap<>();
        List<String> titles = new CopyOnWriteArrayList<>();
        Set<String> badges = new CopyOnWriteArraySet<>();
    }

    @Collection(name = "wrapped")
    static class Wrapped {
        @Id long id;
        Map<String, Integer> scores = Collections.synchronizedMap(new HashMap<>());
    }

    public static class Scores extends ConcurrentHashMap<String, Integer> {}
    public static class Titles extends CopyOnWriteArrayList<String> {}
    public static class NestedLists extends ConcurrentHashMap<String, List<Long>> {}

    @Collection(name = "direct")
    static class Direct {
        @Id long id;
        NestedLists rewards = new NestedLists();
        Set<Long> badges = ConcurrentHashMap.newKeySet();
    }

    @Test
    void usesResolvedTypesForConcreteSubclassesAndKeySetViews() {
        var type = EntityType.of(Direct.class);
        mapper.prepare(type);
        var loaded = (Direct) mapper.decode(type, BsonDocument.parse("{_id:1,rewards:{a:[7]},badges:[3,4,3]}"));
        assertInstanceOf(NestedLists.class, loaded.rewards);
        assertInstanceOf(CopyOnWriteArrayList.class, loaded.rewards.get("a"));
        assertEquals(List.of(7L), loaded.rewards.get("a"));
        assertEquals(Set.of(3L, 4L), loaded.badges);
        loaded.badges.add(5L);
        assertEquals(loaded.badges, ((Direct) mapper.decode(type, mapper.encode(type, loaded))).badges);
    }

    @Collection(name = "nested")
    static class Nested {
        @Id long id;
        String name = "none";
        Map<String, List<Long>> rewards = new NestedLists();
    }

    @Test
    void resolvesNestedListsEvenWhenTheOuterClassBindsBothTypeArguments() {
        var type = EntityType.of(Nested.class);
        mapper.prepare(type);
        var loaded = (Nested) mapper.decode(type, BsonDocument.parse("{_id: 1, name: null, rewards: {daily: [1]}}"));
        assertNull(loaded.name);
        assertInstanceOf(NestedLists.class, loaded.rewards);
        assertInstanceOf(CopyOnWriteArrayList.class, loaded.rewards.get("daily"));
        assertEquals(List.of(1L), loaded.rewards.get("daily"));
    }

    @Test
    void nullCollectionFieldsKeepTheirInitialCollections() {
        var type = EntityType.of(Hero.class);
        mapper.prepare(type);
        var hero = (Hero) mapper.decode(type, BsonDocument.parse("{_id: 1, skills: null, titles: null}"));
        assertInstanceOf(ConcurrentHashMap.class, hero.skills);
        assertInstanceOf(CopyOnWriteArrayList.class, hero.titles);
        hero.skills.put(1, 7L);
        hero.titles.add("first");
        var copy = (Hero) mapper.decode(type, mapper.encode(type, hero));
        assertEquals(Map.of(1, 7L), copy.skills);
        assertEquals(List.of("first"), copy.titles);
    }

    @Collection(name = "specialized")
    static class Specialized {
        static int created;
        @Id long id;
        Map<String, Integer> scores = new Scores();
        List<String> titles = new Titles();
        Specialized() { created++; }
    }

    @Test
    void keepsConcreteCollectionsWithFixedTypeArguments() {
        Specialized.created = 0;
        var type = EntityType.of(Specialized.class);
        mapper.prepare(type);
        assertEquals(1, Specialized.created);
        var original = new Specialized();
        original.id = 1;
        original.scores.put("ann", 42);
        original.titles.add("one");
        var copy = (Specialized) mapper.decode(type, mapper.encode(type, original));
        assertInstanceOf(Scores.class, copy.scores);
        assertInstanceOf(Titles.class, copy.titles);
        assertEquals(original.scores, copy.scores);
        assertEquals(original.titles, copy.titles);
    }

    @Collection(name = "uninitialized")
    static class Uninitialized {
        @Id long id;
        Map<String, Integer> scores;
    }

    @Test
    void refusesAnUninitializedCollectionBeforePreparingMongo() {
        var error = assertThrows(IllegalArgumentException.class, () -> mapper.prepare(EntityType.of(Uninitialized.class)));
        assertTrue(error.getMessage().contains("Uninitialized.scores"));
    }

    @Test
    void rejectsCollidingNumericMapKeys() {
        var type = EntityType.of(NumericKeys.class);
        mapper.prepare(type);
        for (String field : List.of("ints", "longs")) {
            var doc = BsonDocument.parse("{_id: 1, " + field + ": {'01': 111, '1': 222}}");
            var error = assertThrows(IllegalArgumentException.class, () -> mapper.decode(type, doc));
            assertTrue(error.getMessage().contains(field));
            assertTrue(error.getCause().getMessage().contains("duplicate"));
        }
        var valid = (NumericKeys) mapper.decode(type, BsonDocument.parse("{_id: 1, ints: {'01': 7}, names: {'01': 8, '1': 9}}"));
        assertEquals(Map.of(1, 7), valid.ints);
        assertEquals(Map.of("01", 8, "1", 9), valid.names);
    }

    @Collection(name = "numeric")
    static class NumericKeys {
        @Id long id;
        Map<Integer, Integer> ints = new ConcurrentHashMap<>();
        Map<Long, Integer> longs = new ConcurrentHashMap<>();
        Map<String, Integer> names = new ConcurrentHashMap<>();
    }

    @Test
    void decodesNestedValuesIntoConcurrentListsAndRejectsNullMapValues() {
        var type = EntityType.of(Online.class);
        mapper.prepare(type);
        var loaded = (Online) mapper.decode(type, BsonDocument.parse("{_id: 2, rewards: {daily: [5, 8]}}"));
        assertInstanceOf(CopyOnWriteArrayList.class, loaded.rewards.get("daily"));
        loaded.rewards.get("daily").add(13L);
        assertEquals(List.of(5L, 8L, 13L), loaded.rewards.get("daily"));
        var error = assertThrows(IllegalArgumentException.class,
                () -> mapper.decode(type, BsonDocument.parse("{_id: 1, scores: {ann: null}}")));
        assertTrue(error.getMessage().contains("scores"));
        assertTrue(error.getCause().getMessage().contains("ann"));
    }

    @Test
    void rejectsACollectionThatWouldLoseItsSynchronizationAtPrepare() {
        var error = assertThrows(IllegalArgumentException.class, () -> mapper.prepare(EntityType.of(Wrapped.class)));
        assertTrue(error.getMessage().contains("scores"));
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
        hero.id = 1;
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
    void refusesZeroAndMissingIdsBeforeAnyDatabaseCallOrCacheEntry() {
        var type = EntityType.of(Hero.class);
        mapper.prepare(type);
        assertThrows(IllegalArgumentException.class, () -> mapper.load(type, 0L));
        assertThrows(IllegalArgumentException.class, () -> mapper.encode(type, new Hero()));
        var hero = new Hero();
        hero.id = 7L;
        record Row(Object id, Object entity) implements cn.managame.data.spi.Change {}
        var batch = List.of(new Row(0L, hero));
        for (var operation : cn.managame.data.DataOperation.values())
            assertThrows(IllegalArgumentException.class, () -> mapper.write(type, operation, batch));
        for (String json : List.of("{}", "{_id: null}", "{_id: 0}"))
            assertThrows(IllegalArgumentException.class, () -> mapper.decode(type, BsonDocument.parse(json)));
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
            for (var value : List.of(new BsonInt32(max + 1), new BsonInt32(-max - 2), new BsonDouble(1.5), new BsonInt64(1L << 35))) {
                var document = new BsonDocument("_id", new BsonInt64(1)).append(field, value);
                assertThrows(IllegalArgumentException.class, () -> mapper.decode(type, document));
            }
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
    }
}
