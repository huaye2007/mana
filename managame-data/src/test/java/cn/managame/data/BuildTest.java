package cn.managame.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.Fixtures.AllPlayers;
import cn.managame.data.Fixtures.ItemLogs;
import cn.managame.data.Fixtures.Players;
import cn.managame.data.Fixtures.ReportedFailures;
import cn.managame.data.annotation.GroupKey;
import cn.managame.data.annotation.Id;
import cn.managame.data.annotation.Preload;
import cn.managame.data.annotation.Repository;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import cn.managame.data.spi.LogWriter;
import java.lang.reflect.ParameterizedType;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import org.junit.jupiter.api.Test;

/** build checks every repository and entity class, and lets each mapper prepare, before anything starts. */
class BuildTest {
    private final MemoryMapper database = new MemoryMapper();

    static class NoId {
        long id;
    }

    static class TransientKey {
        @Id long id;
        @GroupKey transient long player;
    }

    static class FinalField {
        @Id long id;
        final String name = "";
    }

    static class GroupWithoutMapKey {
        @Id long id;
        @GroupKey long playerId;
    }

    @Repository
    static final class NoIds extends SingleRepository<Long, NoId> {}

    @Repository
    static final class FinalFields extends SingleRepository<Long, FinalField> {}

    @Repository
    static final class WronglyKeyed extends SingleRepository<Integer, Fixtures.Player> {}

    @Repository
    static final class Groups extends GroupRepository<Long, GroupWithoutMapKey> {}

    static class Defaults {
        Map<String, List<Long>> rewards = new ConcurrentHashMap<>();
        Set<String> titles = new CopyOnWriteArraySet<>();
        transient List<String> temporary = new ArrayList<>();
        static Map<Integer, String> shared = new HashMap<>();
    }

    @Test
    void decodesNestedCollectionInterfacesIntoConcurrentCollections() {
        var field = EntityType.of(Defaults.class).fields().getFirst();
        assertSame(ConcurrentHashMap.class, field.initialClass());
        var map = (ParameterizedType) field.valueType();
        assertSame(ConcurrentHashMap.class, map.getRawType());
        assertSame(String.class, map.getActualTypeArguments()[0]);
        var values = (ParameterizedType) map.getActualTypeArguments()[1];
        assertSame(CopyOnWriteArrayList.class, values.getRawType());
        assertSame(Long.class, values.getActualTypeArguments()[0]);
    }

    static class Parent {
        List<Integer> slots = new ArrayList<>();
    }
    static class Unsafe extends Parent { @Id long id; }
    @Repository
    @Preload
    static class UnsafeRows extends SingleRepository<Long, Unsafe> {}
    static class UnsafeMap { Map<String, Long> scores = new HashMap<>(); }
    static class UnsafeSet { Set<String> tags = new HashSet<>(); }
    static class Missing { List<Integer> slots; }
    static class Wrapped { Map<String, Long> scores = Collections.unmodifiableMap(new HashMap<>()); }
    static class Locked { List<String> names = Collections.synchronizedList(new ArrayList<>()); }
    static class Fixed { Map<String, Long> scores = Map.of(); }
    static class Empty { Set<Integer> ids = Collections.emptySet(); }
    static class Singleton { List<Integer> slots = Collections.singletonList(1); }
    static class Nested { Map<String, ArrayList<Integer>> slots = new ConcurrentHashMap<>(); }
    static class UnsafeSlots extends ConcurrentHashMap<String, ArrayList<Integer>> {}
    static class Specialized { Map<String, ArrayList<Integer>> slots = new UnsafeSlots(); }
    static class DirectSpecialized { UnsafeSlots slots = new UnsafeSlots(); }
    @SuppressWarnings("rawtypes")
    static class RawSpecialized { Map slots = new UnsafeSlots(); }
    static class Rewards<T> extends ConcurrentHashMap<String, List<T>> {}
    static class LongRewards extends Rewards<Long> {}
    static class Inventory { LongRewards rewards = new LongRewards(); }
    static class Unknown { List<?> items = new CopyOnWriteArrayList<>(); }
    static class ReadOnlyKeys { Set<Long> ids = new ConcurrentHashMap<Long, Boolean>().keySet(); }
    static class Ordered { Set<String> names = new ConcurrentSkipListSet<>(String.CASE_INSENSITIVE_ORDER); }
    static class OrderedMap { Map<String, Long> scores = new ConcurrentSkipListMap<>(String.CASE_INSENSITIVE_ORDER); }
    static class Dynamic { Map<String, Object> scores = new ConcurrentHashMap<>(); }
    static class Untyped { Object scores = new ConcurrentHashMap<String, Long>(); }

    @Test
    void untypedElementsRequireAFieldSpecificCodec() {
        var dynamic = EntityType.of(Dynamic.class).fields().getFirst();
        assertThrows(IllegalArgumentException.class, dynamic::valueType);
        var untyped = EntityType.of(Untyped.class).fields().getFirst();
        assertThrows(IllegalArgumentException.class, untyped::valueType);
    }

    @Test
    void rejectsDistinctMapKeysMergedByTheComparator() {
        var scores = EntityType.of(OrderedMap.class).fields().getFirst();
        var values = new ConcurrentHashMap<>(Map.of("ABC", 1L, "abc", 2L));
        assertThrows(IllegalArgumentException.class, () -> scores.set(new OrderedMap(), values));
    }

    @Test
    void loadingAConcurrentSetPreservesItsComparator() {
        var row = new Ordered();
        EntityType.of(Ordered.class).fields().getFirst().set(row, new ConcurrentSkipListSet<>(Set.of("ABC")));
        assertTrue(row.names.contains("abc"));
    }

    @Test
    void resolvesTypeVariablesThroughMultipleCollectionSuperclasses() {
        var field = EntityType.of(Inventory.class).fields().getFirst();
        var map = (ParameterizedType) field.valueType();
        var list = (ParameterizedType) map.getActualTypeArguments()[1];
        assertSame(CopyOnWriteArrayList.class, list.getRawType());
        assertSame(Long.class, list.getActualTypeArguments()[0]);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> EntityType.of(Unknown.class)).getMessage().contains("Unknown.items"));
    }

    static class Prefilled {
        Map<String, List<Integer>> slots = new ConcurrentHashMap<>(Map.of("daily", new ArrayList<>()));
    }

    @Test
    void refusesUnsafeFieldsBeforePreparingOrPreloadingTheirTable() {
        var storage = new MemoryMapper() {
            @Override public void prepare(EntityType type) { throw new AssertionError("mapper must not be called"); }
        };
        var error = assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                .repositories(storage, List.of(UnsafeRows.class)).build().close());
        assertTrue(error.getMessage().contains("Parent.slots"));
        assertTrue(error.getMessage().contains("ArrayList"));
        assertTrue(error.getMessage().contains("CopyOnWriteArrayList"));
        assertEquals(0, storage.tableLoads.get());
    }

    @Test
    void requiresWritableConcurrentCollectionsAtStartup() {
        for (Class<?> bad : List.of(UnsafeMap.class, UnsafeSet.class, Missing.class, Wrapped.class, Locked.class,
                Fixed.class, Empty.class, Singleton.class, Nested.class, Specialized.class, DirectSpecialized.class,
                RawSpecialized.class, Prefilled.class, ReadOnlyKeys.class)) {
            var error = assertThrows(IllegalArgumentException.class, () -> EntityType.of(bad), bad.getName());
            assertTrue(error.getMessage().contains(bad.getSimpleName()), error::getMessage);
            assertTrue(error.getMessage().contains("concurrent"), error::getMessage);
        }
    }

    @Test
    void validatesAllEntitiesBeforeTheFirstMapperCall() {
        var storage = new MemoryMapper() {
            @Override public void prepare(EntityType type) { throw new AssertionError("prepared " + type); }
        };
        var error = assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                .repositories(storage, List.of(AllPlayers.class, UnsafeRows.class)).build().close());
        assertTrue(error.getMessage().contains("Parent.slots"));
        assertEquals(0, storage.tableLoads.get());
    }

    @Test
    void doesNotPreloadBeforeAllMappersHavePrepared() {
        var storage = new MemoryMapper();
        var failing = new MemoryMapper() {
            @Override public void prepare(EntityType type) { throw new IllegalStateException("cannot prepare"); }
        };
        var builder = GameData.builder().errorHandler(new ReportedFailures())
                .repositories(storage, List.of(AllPlayers.class)).repositories(failing, List.of(Fixtures.Items.class));
        assertThrows(IllegalStateException.class, builder::build);
        assertEquals(0, storage.tableLoads.get());
    }

    @Test
    void refusesEntityClassesThatDoNotFit() {
        assertThrows(IllegalArgumentException.class, () -> EntityType.of(TransientKey.class));
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(NoIds.class)).build());
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(FinalFields.class)).build());
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(WronglyKeyed.class)).build());
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(Groups.class)).build());
    }

    @Test
    void refusesRepositoriesRegisteredWrongly() {
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(ItemLogs.class)).build());
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).logRepositories((type, logs) -> {}, List.of(Players.class)).build());
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().repositories(database, List.of(Players.class)).repositories(database, List.of(Players.class)));
        assertThrows(IllegalStateException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).build());
        assertThrows(IllegalStateException.class, () -> GameData.builder().repositories(database, List.of(Players.class)).build(), "no errorHandler");
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().cacheExpire(Duration.ZERO));
    }

    @Test
    void passesOnWhatAMapperThrowsWhilePreparing() {
        IllegalStateException refused = new IllegalStateException("no table for Player");
        EntityMapper refusing = new MemoryMapper() {
            @Override public synchronized void prepare(EntityType type) { throw refused; }
        };
        assertSame(refused, assertThrows(IllegalStateException.class, () -> GameData.builder().errorHandler(new ReportedFailures()).repositories(refusing, List.of(Players.class)).build()));
    }

    @Repository
    @Preload
    static class PreloadedLogs extends LogRepository<Fixtures.ItemLog> {}

    @Test
    void rejectsPreloadOnLogsBeforePreparingTheWriter() {
        var writer = new LogWriter() {
            @Override public void prepare(Class<?> type) { throw new AssertionError("prepared " + type); }
            @Override public void write(Class<?> type, List<Object> logs) { throw new AssertionError("wrote " + type); }
        };
        var failure = assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                .logRepositories(writer, List.of(PreloadedLogs.class)).build().close());
        assertTrue(failure.getMessage().contains("@Preload"));
    }

    @Preload
    static class ExplicitPlayers extends SingleRepository<Long, Fixtures.Player> {}

    @Test
    void explicitRegistrationCanPreloadWithoutTheDiscoveryMarker() {
        try (GameData data = GameData.builder().errorHandler(new ReportedFailures())
                .repositories(database, List.of(ExplicitPlayers.class)).build()) {
            assertEquals(1, database.tableLoads.get());
            assertTrue(data.repository(ExplicitPlayers.class).all().isEmpty());
        }
    }

    @Test
    void registrationMethodSelectsTheRoleOfADualBackend() {
        class Store extends MemoryMapper implements LogWriter {
            final List<Object> logs = new ArrayList<>();
            @Override public boolean isRetryable(Throwable failure) { return false; }
            @Override public void write(Class<?> type, List<Object> rows) { logs.addAll(rows); }
        }
        var store = new Store();
        var log = new Fixtures.ItemLog(7, 10, 1);
        try (GameData data = GameData.builder().errorHandler(new ReportedFailures())
                .repositories(store, List.of(AllPlayers.class, Fixtures.Items.class))
                .logRepositories(store, List.of(ItemLogs.class)).build()) {
            assertEquals(1, store.tableLoads.get());
            assertTrue(data.repository(AllPlayers.class).all().isEmpty());
            assertThrows(IllegalStateException.class, () -> data.repository(Fixtures.Items.class).all());
            data.repository(ItemLogs.class).insert(log);
            data.flushLogs();
            assertEquals(List.of(log), store.logs);
        }
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                .repositories(store, List.of(ItemLogs.class)).build().close());
        assertThrows(IllegalArgumentException.class, () -> GameData.builder().errorHandler(new ReportedFailures())
                .logRepositories(store, List.of(Players.class)).build().close());
    }

    @Test
    void takesRepositoriesAsACollection() {
        List<Class<?>> candidates = List.of(Players.class, Fixtures.Items.class, Fixtures.Player.class);
        List<Class<?>> scanned = candidates.stream().filter(type -> type.isAnnotationPresent(Repository.class)).toList();
        assertEquals(List.of(Players.class, Fixtures.Items.class), scanned);
        assertTrue(ItemLogs.class.isAnnotationPresent(Repository.class));
        try (GameData data = GameData.builder().errorHandler(new ReportedFailures()).repositories(database, scanned).build()) {
            assertEquals(Players.class, data.repository(Players.class).getClass());
        }
    }
}
