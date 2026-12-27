package cn.managame.data.mysql;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import cn.managame.data.mysql.Fixtures.Database;
import cn.managame.data.mysql.Fixtures.Json;
import cn.managame.data.mysql.Fixtures.ReportedFailures;
import cn.managame.data.mysql.annotation.Column;
import cn.managame.data.mysql.annotation.Table;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import java.lang.reflect.Type;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import org.junit.jupiter.api.Test;

/** What the entity mapper creates of its tables while GameData is built, and how a field is kept by a codec of the application's. */
class MysqlSchemaTest {
    private final Database database = Fixtures.database();

    @Table(name = "hero")
    static class Hero {
        @Id long id;
        String name;
        int level = 1;
        boolean active = true;
        double rate = 1.5;
        Map<Integer, Long> skills = new ConcurrentHashMap<>();   // a JSON column
        byte[] avatar;

        Hero() {}

        Hero(long id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    @Table(name = "pet")
    static class Pet {
        @Id long uid;
        @GroupKey long ownerId;
        @MapKey int slot;
        int kind;

        Pet() {}

        Pet(long uid, long ownerId, int slot) {
            this.uid = uid;
            this.ownerId = ownerId;
            this.slot = slot;
        }
    }

    @Repository
    @Preload
    static final class AllHeroes extends SingleRepository<Long, Hero> {}

    @Repository
    @Preload
    static final class AllPets extends GroupRepository<Integer, Pet> {}

    @Repository
    static final class Heroes extends SingleRepository<Long, Hero> {}

    @Repository
    static final class Pets extends GroupRepository<Integer, Pet> {}

    /** Expire between calls so reads after a flush go back to the database. */
    private GameData build(EntityMapper mapper, Collection<Class<?>> repositories) {
        return GameData.builder().errorHandler(new ReportedFailures()).repositories(mapper, repositories)
                .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofNanos(1)).build();
    }

    @Test
    void refusesToInventIdsOrUpdateByAPartOfACompositeKey() {
        database.execute("CREATE TABLE pet (owner_id BIGINT DEFAULT 0, slot INT DEFAULT 0, kind INT DEFAULT 0, PRIMARY KEY(owner_id, slot))");
        database.execute("INSERT INTO pet VALUES (101, 1, 2), (102, 1, 5)");
        MysqlEntityMapper mapper = new MysqlEntityMapper(database);
        assertEquals(DATA_LOAD_FAILED, assertThrows(DataException.class, () -> build(mapper, List.of(Pets.class))).errorCode());
        assertThrows(IllegalStateException.class, () -> database.rows("SELECT uid FROM pet"));
        database.execute("ALTER TABLE pet ADD COLUMN uid BIGINT NOT NULL DEFAULT 0");
        database.execute("CREATE UNIQUE INDEX composite ON pet (uid, owner_id)");
        assertThrows(DataException.class, () -> build(mapper, List.of(Pets.class)));
        assertThrows(DataException.class, () -> build(MysqlEntityMapper.builder(database).createMissing(false).build(), List.of(Pets.class)));
        database.execute("UPDATE pet SET uid = owner_id");
        database.execute("CREATE UNIQUE INDEX id_only ON pet (uid)");
        build(mapper, List.of(Pets.class)).close();
    }

    @Test
    void rejectsNullableUniqueIdsBeforePreloadingOrAddingColumns() {
        database.execute("CREATE TABLE pet (uid BIGINT UNIQUE, owner_id BIGINT, slot INT)");
        database.execute("INSERT INTO pet VALUES (0, 1, 1), (NULL, 1, 2), (NULL, 1, 3)");
        for (boolean create : List.of(true, false)) {
            if (!create) database.execute("ALTER TABLE pet ADD COLUMN kind INT");
            var mapper = MysqlEntityMapper.builder(database).createMissing(create).build();
            var error = assertThrows(DataException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                    .repositories(mapper, List.of(AllPets.class)).build().close());
            assertEquals(DATA_LOAD_FAILED, error.errorCode());
            assertTrue(error.getMessage().contains("pet.uid"));
            assertTrue(error.getMessage().contains("NOT NULL"));
            if (create) assertThrows(IllegalStateException.class, () -> database.rows("SELECT kind FROM pet"));
        }
    }

    public static class Scores extends ConcurrentHashMap<String, Integer> {}

    @Test
    void requiresNonNullGroupAndMapKeysEvenWithDefaults() {
        for (String key : List.of("owner_id", "slot")) {
            database.execute("CREATE TABLE pet (uid BIGINT DEFAULT 0 PRIMARY KEY, owner_id BIGINT DEFAULT 0 NOT NULL,"
                    + " slot INT DEFAULT 0 NOT NULL, kind INT DEFAULT 0 NOT NULL)");
            database.execute("ALTER TABLE pet ALTER COLUMN " + key + " DROP NOT NULL");
            for (boolean create : List.of(true, false)) {
                var mapper = MysqlEntityMapper.builder(database).createMissing(create).build();
                var error = assertThrows(DataException.class, () -> build(mapper, List.of(Pets.class)).close());
                assertTrue(error.getMessage().contains("pet." + key), error::getMessage);
                assertTrue(error.getMessage().contains("NOT NULL"));
            }
            database.execute("DROP TABLE pet");
        }
    }

    @Test
    void rejectsZeroIdsAtTheMapperBoundary() {
        var mapper = new MysqlEntityMapper(database);
        var type = EntityType.of(Pet.class);
        mapper.prepare(type);
        assertThrows(IllegalArgumentException.class, () -> mapper.load(type, 0L));
        record Row(Object id, Object entity) implements cn.managame.data.spi.Change {}
        var batch = List.of(new Row(0L, new Pet()));
        for (var operation : cn.managame.data.DataOperation.values())
            assertThrows(IllegalArgumentException.class, () -> mapper.write(type, operation, batch));
        assertTrue(database.rows("SELECT uid FROM pet").isEmpty());
        database.execute("INSERT INTO pet (uid) VALUES (0)");
        assertThrows(IllegalArgumentException.class, () -> mapper.write(type, cn.managame.data.DataOperation.DELETE, List.of(new Row("0", null))));
        assertEquals(1, database.rows("SELECT uid FROM pet").size());
    }

    @Table(name = "account")
    static class Account {
        @Id String id;
        @GroupKey String owner;
        @MapKey int slot;
    }

    @Test
    void refusesNumericArgumentsForTextKeysBeforeJdbcCanCoerceThem() {
        var mapper = new MysqlEntityMapper(database);
        var type = EntityType.of(Account.class);
        mapper.prepare(type);
        database.execute("INSERT INTO account VALUES ('1', '1', 1), ('01', '01', 2)");
        record Row(Object id, Object entity) implements cn.managame.data.spi.Change {}
        assertThrows(IllegalArgumentException.class, () -> mapper.load(type, 1L));
        assertThrows(IllegalArgumentException.class, () -> mapper.loadGroup(type, GroupKeys.of(1L)));
        assertThrows(IllegalArgumentException.class, () -> mapper.write(type, cn.managame.data.DataOperation.DELETE, List.of(new Row(1L, null))));
        assertEquals(2, database.rows("SELECT id FROM account").size());
    }

    @Table(name = "options")
    static class Options {
        @Id long id;
        boolean enabled;
        @Column(defaultValue = "42") int points = 8;
        short rank = 3;
    }

    @Table(name = "bad_default")
    static class BadDefault {
        @Id long id;
        @Column(defaultValue = "NULL") int score;
    }

    @Test
    void usesFalseConstructorValuesAndExplicitDefaultsAndRejectsNull() {
        var mapper = new MysqlEntityMapper(database);
        mapper.prepare(EntityType.of(Options.class));
        database.execute("INSERT INTO options (id) VALUES (1)");
        var options = database.rows("SELECT enabled, points, rank FROM options").getFirst();
        assertEquals(0, ((Number) options.get(0)).intValue());
        assertEquals(42, options.get(1));
        assertEquals(3, ((Number) options.get(2)).intValue());
        assertThrows(IllegalArgumentException.class, () -> mapper.prepare(EntityType.of(BadDefault.class)));
    }

    @Test
    void createsDefaultsForPrimitiveKeysAndOrdinaryColumns() {
        build(new MysqlEntityMapper(database), List.of(Pets.class)).close();
        database.execute("INSERT INTO pet (kind) VALUES (5)");
        assertEquals(List.of(List.of(0L, 0L, 0, 5)), database.rows("SELECT uid, owner_id, slot, kind FROM pet"));
        try (var data = build(new MysqlEntityMapper(database), List.of(Pets.class))) {
            var pets = data.repository(Pets.class);
            assertEquals(DATA_LOAD_FAILED, assertThrows(DataException.class, () -> pets.getGroup(GroupKeys.of(0L))).errorCode());
        }
        assertThrows(DataException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                .repositories(new MysqlEntityMapper(database), List.of(AllPets.class)).build().close());
    }

    @Test
    void rejectsMissingPrimitiveDefaultsOnExistingTables() {
        for (String column : List.of("uid", "owner_id", "slot", "kind")) {
            database.execute("CREATE TABLE pet (uid BIGINT DEFAULT 0 PRIMARY KEY, owner_id BIGINT DEFAULT 0 NOT NULL,"
                    + " slot INT DEFAULT 0 NOT NULL, kind INT DEFAULT 0 NOT NULL)");
            database.execute("ALTER TABLE pet ALTER COLUMN " + column + " DROP DEFAULT");
            for (boolean create : List.of(true, false)) {
                var mapper = MysqlEntityMapper.builder(database).createMissing(create).build();
                var error = assertThrows(DataException.class, () -> build(mapper, List.of(Pets.class)).close());
                assertTrue(error.getMessage().contains("pet." + column), error::getMessage);
                assertTrue(error.getMessage().contains("DEFAULT"));
            }
            database.execute("DROP TABLE pet");
        }
    }

    static class Titles extends CopyOnWriteArrayList<String> {}

    @Table(name = "profile")
    static class Profile {
        static int created;
        @Id long id;
        Map<String, Integer> scores = new Scores();
        List<String> titles = new Titles();
        Profile() { created++; }
    }

    @Repository
    static final class Profiles extends SingleRepository<Long, Profile> {}

    @Test
    void preparesOnceAndRestoresConcurrentSubclassesWithFixedTypeArguments() {
        Profile.created = 0;
        try (var data = build(new MysqlEntityMapper(database, new Json()), List.of(Profiles.class))) {
            assertEquals(1, Profile.created);
            var profiles = data.repository(Profiles.class);
            var profile = new Profile();
            profile.id = 1L;
            profile.scores.put("ann", 42);
            profile.titles.add("one");
            profiles.insert(profile);
            data.flush();
            var loaded = profiles.get(1L);
            assertInstanceOf(Scores.class, loaded.scores);
            assertInstanceOf(Titles.class, loaded.titles);
            assertEquals(profile.scores, loaded.scores);
            assertEquals(profile.titles, loaded.titles);
        }
    }

    @Test
    void jsonLoadsKeepConcurrentCollectionsIncludingNestedValues() {
        try (var data = build(new MysqlEntityMapper(database, new Json()), List.of(Loadouts.class))) {
            var bags = data.repository(Loadouts.class);
            var original = new Loadout();
            original.id = 1;
            original.amounts.putAll(Map.of(1, 3L, 2, 4L));
            original.titles.addAll(List.of("one", "two"));
            original.badges.addAll(Set.of(1, 2));
            original.rewards.put("daily", new CopyOnWriteArrayList<>(List.of(5L, 8L)));
            bags.insert(original);
            data.flush();
            var loaded = bags.get(1L);
            assertInstanceOf(ConcurrentHashMap.class, loaded.amounts);
            assertInstanceOf(CopyOnWriteArrayList.class, loaded.titles);
            assertInstanceOf(CopyOnWriteArraySet.class, loaded.badges);
            assertInstanceOf(ConcurrentHashMap.class, loaded.rewards);
            assertInstanceOf(CopyOnWriteArrayList.class, loaded.rewards.get("daily"));
            loaded.amounts.merge(1, 1L, Long::sum);
            loaded.titles.add("three");
            loaded.badges.add(3);
            loaded.rewards.get("daily").add(13L);
            bags.update(loaded);
            data.flush();
            var stored = bags.get(1L);
            assertEquals(Map.of(1, 4L, 2, 4L), stored.amounts);
            assertEquals(List.of("one", "two", "three"), stored.titles);
            assertEquals(Set.of(1, 2, 3), stored.badges);
            assertEquals(List.of(5L, 8L, 13L), stored.rewards.get("daily"));
        }
    }

    @Table(name = "loadout")
    static class Loadout {
        @Id long id;
        Map<Integer, Long> amounts = new ConcurrentHashMap<>();
        List<String> titles = new CopyOnWriteArrayList<>();
        Collection<Integer> badges = new CopyOnWriteArraySet<>();
        Map<String, List<Long>> rewards = new ConcurrentHashMap<>();
    }

    @Repository
    static final class Loadouts extends SingleRepository<Long, Loadout> {}

    @Test
    void refusesAPlainMapFromACustomCodecBeforePreloadingIt() {
        var json = new JsonCodec() {
            @Override public String encode(Object value) { return "{}"; }
            @Override public Object decode(String json, Type type) { return new HashMap<>(); }
        };
        var mapper = new MysqlEntityMapper(database, json);
        try (var data = build(mapper, List.of(Heroes.class))) {
            data.repository(Heroes.class).insert(new Hero(1L, "ann"));
        }
        var failure = assertThrows(DataException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                .repositories(mapper, List.of(AllHeroes.class)).build().close());
        assertEquals(DATA_LOAD_FAILED, failure.errorCode());
        assertTrue(failure.getCause().getMessage().contains("Hero.skills"));
        assertTrue(failure.getCause().getMessage().contains("java.util.HashMap"));
    }

    static class NestedLists extends ConcurrentHashMap<String, List<Long>> {}
    static class NestedRewards {
        Map<String, List<Long>> rewards = new NestedLists();
    }

    static class Direct {
        NestedLists rewards = new NestedLists();
    }

    @Test
    void resolvesNestedListsInAConcreteFieldDeclaration() {
        var field = EntityType.of(Direct.class).fields().getFirst();
        var loaded = new Direct();
        field.set(loaded, new Json().decode("{\"daily\":[7]}", field.valueType()));
        assertInstanceOf(NestedLists.class, loaded.rewards);
        assertInstanceOf(CopyOnWriteArrayList.class, loaded.rewards.get("daily"));
        assertEquals(List.of(7L), loaded.rewards.get("daily"));
    }

    @Test
    void resolvesNestedListsWhenTheOuterMapBindsBothTypeArguments() {
        var field = EntityType.of(NestedRewards.class).fields().getFirst();
        var decoded = assertInstanceOf(ConcurrentHashMap.class, new Json().decode("{\"daily\":[1]}", field.valueType()));
        assertInstanceOf(CopyOnWriteArrayList.class, decoded.get("daily"));
        assertEquals(List.of(1L), decoded.get("daily"));
    }

    @SuppressWarnings("rawtypes")
    static class RawMap {
        Map scores = new ConcurrentHashMap<>();
    }

    @SuppressWarnings("rawtypes")
    static class RawList {
        Map<String, List> lists = new ConcurrentHashMap<>();
    }

    @Table(name = "daily_rewards")
    static class Dynamic {
        Map<String, List<Object>> lists = new ConcurrentHashMap<>();
        @Id long id;
    }

    static class Amounts {
        Map<String, Long> amounts = new StringMap<>();
    }

    static class StringMap<V> extends ConcurrentHashMap<String, V> {}

    @Test
    void jsonUsesOneIteratorEvenIfTheListIsClearedWhileEncoding() {
        var titles = new CopyOnWriteArrayList<>(List.of("one", "two")) {
            @Override public Iterator<String> iterator() {
                var snapshot = super.iterator();
                clear();
                return snapshot;
            }

            @Override public String get(int index) {
                throw new AssertionError("a concurrent clear can invalidate an index");
            }
        };
        assertEquals("{\"daily\":[\"one\",\"two\"]}", new Json().encode(Map.of("daily", titles)));
        assertTrue(titles.isEmpty());
    }

    @Test
    void jsonRequiresKnownElementTypesBeforeDecoding() {
        for (var row : List.of(RawMap.class, RawList.class, Dynamic.class)) {
            var type = EntityType.of(row);
            var field = type.fields().getFirst();
            assertThrows(IllegalArgumentException.class, () -> new MysqlColumn(type, field, new Json(), ignored -> null));
        }
        var field = EntityType.of(Amounts.class).fields().getFirst();
        var copy = new Json().decode("{\"x\":1}", field.valueType());
        assertEquals(1L, assertInstanceOf(ConcurrentHashMap.class, copy).get("x"));
    }

    @Test
    void aColumnCodecCanSupplyTheTypeOfDynamicElements() throws Exception {
        var type = EntityType.of(Dynamic.class);
        var codec = new ColumnCodec() {
            @Override public String columnType() { return "BIGINT"; }
            @Override public Object encode(Object value) { return ((List<?>) ((Map<?, ?>) value).get("daily")).getFirst(); }
            @Override public Object decode(ResultSet rows, int index) throws SQLException {
                return new ConcurrentHashMap<>(Map.of("daily", new CopyOnWriteArrayList<>(List.of(rows.getLong(index)))));
            }
        };
        var mapper = MysqlEntityMapper.builder(database).columnCodecs(ignored -> codec).build();
        mapper.prepare(type);
        database.execute("INSERT INTO daily_rewards (id, lists) VALUES (1, 7)");
        var loaded = (Dynamic) mapper.load(type, 1L);
        assertEquals(List.of(7L), loaded.lists.get("daily"));
        assertInstanceOf(CopyOnWriteArrayList.class, loaded.lists.get("daily"));
    }

    @Table(name = "pet")
    static class TextSlot {
        @Id long uid;
        @GroupKey long ownerId;
        @MapKey String slot;
    }

    @Test
    void requiresEnoughBitsForEachIntegerKey() {
        for (String key : List.of("uid", "owner_id", "slot")) {
            database.execute("CREATE TABLE pet (uid " + (key.equals("uid") ? "INT" : "BIGINT") + " DEFAULT 0 PRIMARY KEY, "
                    + "owner_id " + (key.equals("owner_id") ? "INT" : "BIGINT") + " NOT NULL DEFAULT 0, "
                    + "slot " + (key.equals("slot") ? "SMALLINT" : "INT") + " NOT NULL DEFAULT 0, kind INT DEFAULT 0)");
            for (boolean create : List.of(false, true)) {
                var mapper = MysqlEntityMapper.builder(database).createMissing(create).build();
                var failure = assertThrows(DataException.class, () -> build(mapper, List.of(Pets.class)).close());
                assertTrue(failure.getMessage().contains("pet." + key), failure::getMessage);
            }
            database.execute("DROP TABLE pet");
        }
    }

    @Test
    void rejectsMapKeyTypesThatWouldMergeDistinctSlots() {
        database.execute("CREATE TABLE pet (uid BIGINT DEFAULT 0 PRIMARY KEY, owner_id BIGINT NOT NULL DEFAULT 0, "
                + "slot VARCHAR(32) NOT NULL DEFAULT '0', kind INT NOT NULL DEFAULT 0)");
        database.execute("INSERT INTO pet VALUES (1, 7, '1', 1), (2, 7, '01', 2)");
        for (boolean create : List.of(true, false)) {
            var mapper = MysqlEntityMapper.builder(database).createMissing(create).build();
            var failure = assertThrows(DataException.class, () -> build(mapper, List.of(Pets.class)).close());
            assertEquals(DATA_LOAD_FAILED, failure.errorCode());
            assertTrue(failure.getMessage().contains("pet.slot"), failure::getMessage);
        }
        database.execute("DROP TABLE pet");
        database.execute("CREATE TABLE pet (uid BIGINT DEFAULT 0 PRIMARY KEY, owner_id BIGINT NOT NULL DEFAULT 0, slot INT NOT NULL DEFAULT 0)");
        for (boolean create : List.of(true, false)) {
            var mapper = MysqlEntityMapper.builder(database).createMissing(create).build();
            var failure = assertThrows(DataException.class, () -> mapper.prepare(EntityType.of(TextSlot.class)));
            assertTrue(failure.getMessage().contains("pet.slot"), failure::getMessage);
        }
    }

    @Test
    void rejectsNumericLookupsOnStringIdsAndGroupKeys() {
        database.execute("CREATE TABLE pet (uid VARCHAR(32) PRIMARY KEY, owner_id BIGINT, slot INT, kind INT)");
        database.execute("INSERT INTO pet VALUES ('1', 7, 1, 1), ('01', 7, 2, 2)");
        for (boolean create : List.of(true, false)) {
            MysqlEntityMapper mapper = MysqlEntityMapper.builder(database).createMissing(create).build();
            DataException failure = assertThrows(DataException.class, () -> build(mapper, List.of(Pets.class)));
            assertEquals(DATA_LOAD_FAILED, failure.errorCode());
            assertTrue(failure.getMessage().contains("pet.uid"));
        }
        database.execute("DROP TABLE pet");
        database.execute("CREATE TABLE pet (uid BIGINT DEFAULT 0 PRIMARY KEY, owner_id VARCHAR(32), slot INT DEFAULT 0)");
        DataException failure = assertThrows(DataException.class, () -> build(new MysqlEntityMapper(database), List.of(Pets.class)));
        assertTrue(failure.getMessage().contains("pet.owner_id"));
        assertThrows(IllegalStateException.class, () -> database.rows("SELECT kind FROM pet"));
    }

    @Test
    void createsTheTableOfAnEntityThatHasNone() {
        try (GameData data = build(new MysqlEntityMapper(database, new Json()), List.of(Heroes.class))) {
            Heroes heroes = data.repository(Heroes.class);
            Hero hero = new Hero(1, "kay");
            hero.skills.put(11, 2L);
            hero.avatar = new byte[] {1, 2};
            heroes.insert(hero);
            data.flush();

            Hero loaded = heroes.get(1L);
            assertEquals("kay", loaded.name);
            assertEquals(1, loaded.level);
            assertTrue(loaded.active);
            assertEquals(1.5, loaded.rate);
            assertEquals(Map.of(11, 2L), loaded.skills);
            assertArrayEquals(new byte[] {1, 2}, loaded.avatar);
        }
        assertEquals(List.of(List.of(1L, "kay", 1)), database.rows("SELECT id, name, level FROM hero"));
        assertThrows(IllegalStateException.class, () -> database.execute("INSERT INTO hero (id) VALUES (1)"), "the id is the primary key");
    }

    @Test
    void addsTheColumnsOfFieldsAddedSinceTheTableWasMade() {
        database.execute("CREATE TABLE hero (id BIGINT DEFAULT 0 PRIMARY KEY, name VARCHAR(32))");
        database.execute("INSERT INTO hero VALUES (7, 'old')");
        try (GameData data = build(new MysqlEntityMapper(database, new Json()), List.of(Heroes.class))) {
            Hero stored = data.repository(Heroes.class).get(7L);
            assertEquals("old", stored.name);
            assertEquals(1, stored.level, "a column added for a primitive defaults to what the constructor gives the field");
            assertTrue(stored.active);
            assertEquals(1.5, stored.rate);
            assertInstanceOf(ConcurrentHashMap.class, stored.skills, "a column that is NULL leaves the field as the constructor made it");
            assertNull(stored.avatar);
        }
        assertEquals(List.of(List.of(7L, "old", 1)), database.rows("SELECT id, name, level FROM hero"));
    }

    @Table(name = "profile")
    static class WideProfile {
        @Id long id;
        @Column(name = "display_name", type = "varchar(1024)") String name;
        @Column(type = "VARCHAR(12)") String title;
        @Column(type = "TEXT") String description;
        @Column(type = "TEXT") String tag;
        String note;
    }

    @Table(name = "labels")
    static class Label {
        @Id @Column(type = "VARCHAR(32)") String id;
        @GroupKey @Column(type = "VARCHAR(32)") String owner;
        @MapKey @Column(type = "VARCHAR(32)") String slot;
        @Column(type = "TEXT") String fixed;
    }

    @Test
    void leavesKeysAndOtherTypesAloneEvenWithoutAnIndex() {
        database.execute("CREATE TABLE labels (id VARCHAR(8) PRIMARY KEY, owner VARCHAR(8) NOT NULL,"
                + " slot VARCHAR(8) NOT NULL, fixed CHAR(8))");
        new MysqlEntityMapper(database).prepare(EntityType.of(Label.class, true));
        assertEquals(List.of(List.of(4L)), database.rows("SELECT COUNT(*) FROM information_schema.columns"
                + " WHERE table_name = 'labels' AND character_maximum_length = 8"));
    }

    @Test
    void widensOnlyExplicitUnindexedTextAndNeverShrinks() {
        database.execute("CREATE TABLE profile (id BIGINT DEFAULT 0 PRIMARY KEY, display_name VARCHAR(64) NOT NULL DEFAULT 'new',"
                + " title VARCHAR(128), description VARCHAR(12), tag VARCHAR(16), note VARCHAR(8))");
        database.execute("CREATE INDEX tags ON profile (note, tag)");
        database.execute("INSERT INTO profile VALUES (1, 'old', REPEAT('a', 128), 'bio', 'tag', 'note')");
        EntityType type = EntityType.of(WideProfile.class);
        String lengths = "SELECT character_maximum_length FROM information_schema.columns WHERE table_name = 'profile'"
                + " AND column_name IN ('display_name', 'title', 'tag', 'note') ORDER BY ordinal_position";
        MysqlEntityMapper.builder(database).createMissing(false).build().prepare(type);
        assertEquals(List.of(List.of(64L), List.of(128L), List.of(16L), List.of(8L)), database.rows(lengths));
        new MysqlEntityMapper(database).prepare(type);
        database.execute("INSERT INTO profile (id, description) VALUES (2, REPEAT('a', 5000))");
        database.execute("INSERT INTO profile (id, display_name) VALUES (3, REPEAT('b', 1024))");
        new MysqlEntityMapper(database).prepare(type);
        assertEquals(List.of(List.of(1024L), List.of(128L), List.of(16L), List.of(8L)), database.rows(lengths));
        assertEquals(List.of(List.of("old", 128L, "bio")),
                database.rows("SELECT display_name, CHAR_LENGTH(title), description FROM profile WHERE id = 1"));
        assertEquals(List.of(List.of("new", 5000L)),
                database.rows("SELECT display_name, CHAR_LENGTH(description) FROM profile WHERE id = 2"));
        assertThrows(IllegalStateException.class, () -> database.execute("INSERT INTO profile (id, display_name) VALUES (4, NULL)"));
    }

    @Test
    void theApplicationAssignsSlotsToExistingRowsBeforeLoadingTheGroup() {
        database.execute("CREATE TABLE pet (uid BIGINT DEFAULT 0 PRIMARY KEY, owner_id BIGINT NOT NULL DEFAULT 0, kind INT NOT NULL DEFAULT 0)");
        database.execute("INSERT INTO pet VALUES (1, 7, 1), (2, 7, 2)");
        try (GameData data = build(new MysqlEntityMapper(database), List.of(Pets.class))) {
            assertEquals(List.of(List.of(0), List.of(0)), database.rows("SELECT slot FROM pet ORDER BY uid"));
            database.execute("UPDATE pet SET slot = 1 WHERE uid = 2");
            assertEquals(Set.of(0, 1), data.repository(Pets.class).getGroup(GroupKeys.of(7L)).keySet());
        }
    }

    @Test
    void preloadedGroupsNeedOnlyTheIdIndexAndKeepExistingIndexes() {
        try (var data = build(new MysqlEntityMapper(database), List.of(AllPets.class))) {
            assertTrue(secondaryIndexColumns("pet").isEmpty());
            data.repository(AllPets.class).insert(new Pet(1, 100, 0));
        }
        try (var data = build(new MysqlEntityMapper(database), List.of(AllPets.class))) {
            assertEquals(1L, data.repository(AllPets.class).get(GroupKeys.of(100L), 0).uid);
            assertTrue(secondaryIndexColumns("pet").isEmpty());
        }
        build(new MysqlEntityMapper(database), List.of(Pets.class)).close();
        build(new MysqlEntityMapper(database), List.of(AllPets.class)).close();
        assertEquals(List.of(List.of("owner_id", false)), secondaryIndexColumns("pet"));
    }

    @Test
    void indexesOnlyGroupColumnsAndChecksMapKeysInMemory() {
        try (GameData data = build(new MysqlEntityMapper(database), List.of(Pets.class))) {
            Pets pets = data.repository(Pets.class);
            pets.insert(new Pet(1, 100, 0));
            pets.insert(new Pet(2, 100, 1));
            data.flush();
            GroupKeys group = GroupKeys.of(100L);
            pets.update(group, 1, pet -> pet.kind = 4);
            data.flush();
            assertTrue(database.prepared.contains("UPDATE `pet` SET `kind` = ? WHERE `uid` = ?"));
            assertEquals(2, pets.getGroup(group).size());
            assertEquals(4, pets.get(group, 1).kind);
            assertThrows(IllegalStateException.class, () -> pets.insert(new Pet(3, 100, 0)));
        }
        assertEquals(List.of(List.of("owner_id", false)), secondaryIndexColumns("pet"));
        database.execute("INSERT INTO pet (uid, owner_id, slot, kind) VALUES (3, 100, 0, 0)");
    }

    @Test
    void addsTheGroupIndexEvenWhenStoredMapKeysRepeat() {
        database.execute("CREATE TABLE pet (uid BIGINT DEFAULT 0 PRIMARY KEY, owner_id BIGINT NOT NULL DEFAULT 0, slot INT NOT NULL DEFAULT 0, kind INT NOT NULL DEFAULT 0)");
        database.execute("INSERT INTO pet VALUES (1, 100, 0, 0), (2, 100, 0, 0)");
        try (GameData data = build(new MysqlEntityMapper(database), List.of(Pets.class))) {
            assertEquals(List.of(List.of("owner_id", false)), secondaryIndexColumns("pet"));
            Pets pets = data.repository(Pets.class);
            assertEquals(DATA_LOAD_FAILED, assertThrows(DataException.class, () -> pets.getGroup(GroupKeys.of(100L))).errorCode());
        }
    }

    @Test
    void reusesAnExistingUniqueIndexStartingWithTheGroup() {
        database.execute("CREATE TABLE pet (uid BIGINT DEFAULT 0 PRIMARY KEY, owner_id BIGINT NOT NULL DEFAULT 0, slot INT NOT NULL DEFAULT 0, kind INT NOT NULL DEFAULT 0)");
        database.execute("CREATE UNIQUE INDEX pet_owner_slot ON pet (owner_id, slot)");
        build(new MysqlEntityMapper(database), List.of(Pets.class)).close();
        assertEquals(List.of(List.of("owner_id", true), List.of("slot", true)), secondaryIndexColumns("pet"));
    }

    @Table(name = "bag")
    static class Bag {
        @Id long uid;
        @GroupKey(order = 2) long ownerId;
        @GroupKey(order = 1) @Column(name = "zone_id") int zone;
        @MapKey int slot;
    }

    @Repository
    static final class Bags extends GroupRepository<Integer, Bag> {}

    @Test
    void indexesAllGroupColumnsInAnnotationOrder() {
        build(new MysqlEntityMapper(database), List.of(Bags.class)).close();
        assertEquals(List.of(List.of("zone_id", false), List.of("owner_id", false)), secondaryIndexColumns("bag"));
    }

    private List<List<Object>> secondaryIndexColumns(String table) {
        return database.rows("SELECT column_name, is_unique FROM information_schema.index_columns "
                + "WHERE table_name = '" + table + "' AND column_name <> 'uid' ORDER BY ordinal_position");
    }

    @Test
    void createsNothingWhenToldToLeaveTheTablesAlone() {
        MysqlEntityMapper checksOnly = MysqlEntityMapper.builder(database).json(new Json()).createMissing(false).build();
        assertEquals(DATA_LOAD_FAILED, assertThrows(DataException.class, () -> build(checksOnly, List.of(Heroes.class))).errorCode(), "no table");
        assertThrows(IllegalStateException.class, () -> database.rows("SELECT id FROM hero"));

        database.execute("CREATE TABLE hero (id BIGINT DEFAULT 0 PRIMARY KEY, name VARCHAR(32))");
        assertEquals(DATA_LOAD_FAILED, assertThrows(DataException.class, () -> build(checksOnly, List.of(Heroes.class))).errorCode(), "no column");
        assertThrows(IllegalStateException.class, () -> database.rows("SELECT level FROM hero"));

        database.execute("CREATE TABLE pet (uid BIGINT DEFAULT 0 PRIMARY KEY, owner_id BIGINT NOT NULL DEFAULT 0, slot INT NOT NULL DEFAULT 0, kind INT DEFAULT 0)");
        build(checksOnly, List.of(Pets.class)).close();
        assertTrue(secondaryIndexColumns("pet").isEmpty());
    }

    enum Grade { NOVICE, MASTER }

    @Table(name = "knight")
    static class Knight {
        @Id long id;
        Grade grade = Grade.NOVICE;
        Instant joined;
        @Column(type = "VARCHAR(32)", defaultValue = "'nobody'") String title;
        @Column(name = "pts", defaultValue = "7") Integer points;

        Knight() {}

        Knight(long id) { this.id = id; }
    }

    @Repository
    static final class Knights extends SingleRepository<Long, Knight> {}

    /** An enum kept as its name: the application's own way to keep a field. */
    record EnumAsName(Class<? extends Enum<?>> type) implements ColumnCodec {
        @Override public String columnType() { return "VARCHAR(32)"; }

        @Override public Object encode(Object value) { return ((Enum<?>) value).name(); }

        @Override @SuppressWarnings({"unchecked", "rawtypes"}) public Object decode(ResultSet resultSet, int index) throws SQLException {
            String name = resultSet.getString(index);
            return name == null ? null : Enum.valueOf((Class) type, name);
        }
    }

    /** An Instant kept as its milliseconds. */
    static final class InstantAsMillis implements ColumnCodec {
        @Override public String columnType() { return "BIGINT"; }

        @Override public Object encode(Object value) { return ((Instant) value).toEpochMilli(); }

        @Override public Object decode(ResultSet resultSet, int index) throws SQLException {
            long millis = resultSet.getLong(index);
            return resultSet.wasNull() ? null : Instant.ofEpochMilli(millis);
        }
    }

    @SuppressWarnings("unchecked")
    private MysqlEntityMapper withCodecs() {
        return MysqlEntityMapper.builder(database).columnCodecs(field -> field.type().isEnum() ? new EnumAsName((Class<? extends Enum<?>>) field.type())
                : field.type() == Instant.class ? new InstantAsMillis() : null).build();
    }

    @Test
    void keepsAFieldAsTheApplicationsCodecForItSays() {
        try (GameData data = build(withCodecs(), List.of(Knights.class))) {
            Knights knights = data.repository(Knights.class);
            Knight knight = new Knight(1);
            knight.grade = Grade.MASTER;
            knight.joined = Instant.ofEpochMilli(1234);
            knights.insert(knight);
            data.flush();

            Knight loaded = knights.get(1L);
            assertEquals(Grade.MASTER, loaded.grade);
            assertEquals(Instant.ofEpochMilli(1234), loaded.joined);
        }
        assertEquals(List.of(List.of("MASTER", 1234L)), database.rows("SELECT grade, joined FROM knight"), "as the codecs wrote them, in the columns they named");
    }

    @Test
    void createsAColumnAsItsAnnotationSays() {
        database.execute("CREATE TABLE knight (id BIGINT DEFAULT 0 PRIMARY KEY)");
        database.execute("INSERT INTO knight VALUES (1)");
        try (GameData data = build(withCodecs(), List.of(Knights.class))) {
            Knight stored = data.repository(Knights.class).get(1L);
            assertEquals("nobody", stored.title, "the DEFAULT of the annotation, in a row stored before the column was added");
            assertEquals(7, stored.points);
            assertEquals(Grade.NOVICE, stored.grade, "no DEFAULT for a field that is no primitive: NULL, so as the constructor made it");
            assertNull(stored.joined);
        }
        assertEquals(List.of(List.of("nobody", 7)), database.rows("SELECT title, pts FROM knight"));
    }
}
