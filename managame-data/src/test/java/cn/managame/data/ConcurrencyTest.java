package cn.managame.data;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.Fixtures.Item;
import cn.managame.data.Fixtures.Items;
import cn.managame.data.Fixtures.Player;
import cn.managame.data.Fixtures.Players;
import cn.managame.data.Fixtures.ReportedFailures;
import com.github.benmanes.caffeine.cache.Cache;
import java.lang.management.ManagementFactory;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** Business threads change their own players while rounds write them every few milliseconds. */
class ConcurrencyTest {
    private static final int PLAYERS = 64, CHANGES = 200;

    @Test
    void anUpdateWaitsForAGroupStillBeingReloaded() throws Exception {
        var database = new MemoryMapper();
        var key = GroupKeys.of(1L);
        try (var data = GameData.builder().repositories(database, List.of(Items.class))
                .errorHandler(new ReportedFailures()).flushInterval(Duration.ofMinutes(1)).build();
             var threads = Executors.newFixedThreadPool(2)) {
            database.put(Item.class, new Item(11, 1, 0, 7, 100));
            var items = data.repository(Items.class);
            var original = items.get(key, 0);
            var cache = cache(items);
            var started = new CountDownLatch(1);
            database.loadGate = new CountDownLatch(1);
            try {
                var update = threads.submit(() -> items.update(key, 0, item -> {
                    cache.invalidateAll();
                    threads.submit(() -> items.getGroup(key));
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    while (database.loads.get() < 2 && System.nanoTime() < deadline) Thread.yield();
                    item.amount++;
                    started.countDown();
                }));
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertEquals(2, database.loads.get());
                assertThrows(TimeoutException.class, () -> update.get(100, TimeUnit.MILLISECONDS));
                database.loadGate.countDown();
                assertTrue(update.get(5, TimeUnit.SECONDS));
                assertSame(original, items.get(key, 0));
                assertEquals(101, original.amount);
            } finally {
                database.loadGate.countDown();
            }
        }
    }

    @Test
    void aReadAfterExpiryDuringAnUpdateCannotLeaveTheCacheBehind() throws Exception {
        MemoryMapper database = new MemoryMapper();
        try (var data = GameData.builder().repositories(database, List.of(Players.class, Items.class))
                .errorHandler(new ReportedFailures()).flushInterval(Duration.ofMinutes(1)).build();
             var reader = Executors.newSingleThreadExecutor()) {
            Players players = data.repository(Players.class);
            Items items = data.repository(Items.class);
            GroupKeys key = GroupKeys.of(1L);
            database.put(Player.class, new Player(1, "ann"));
            database.put(Item.class, new Item(11, 1, 0, 7, 100));
            var ids = cache(players);
            var groups = cache(items);
            assertTrue(players.update(1L, player -> {
                ids.invalidateAll();
                var reload = reader.submit(() -> players.get(1L));
                assertNotSame(player, assertDoesNotThrow(() -> reload.get(5, TimeUnit.SECONDS)));
                player.gold += 20;
            }));
            data.flush();
            players.update(1L, player -> player.gold++);
            data.flush();
            assertEquals(21L, database.rows(Player.class).getFirst().get("gold"));

            assertTrue(items.update(key, 0, item -> {
                groups.invalidateAll();
                var reload = reader.submit(() -> items.get(key, 0));
                assertNotSame(item, assertDoesNotThrow(() -> reload.get(5, TimeUnit.SECONDS)));
                item.amount += 20;
            }));
            data.flush();
            items.update(key, 0, item -> item.amount++);
            data.flush();
            assertEquals(121, database.rows(Item.class).getFirst().get("amount"));
        }
    }

    @Test
    void aSlowFactoryCannotReplaceAnInsertThatHasAlreadyExpired() {
        var database = new MemoryMapper();
        try (var data = GameData.builder().repositories(database, List.of(Players.class)).errorHandler(new ReportedFailures())
                .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofNanos(1)).build()) {
            var players = data.repository(Players.class);
            Player result = players.getOrCreate(1L, id -> {
                players.insert(new Player(id, "first"));
                data.flush();
                return new Player(id, "second");
            });
            assertEquals("first", result.name);
            data.flush();
            assertEquals(1, database.writes.get());
        }
    }

    @Test
    void aReloadBeforeRecordingADirectUpdateCannotHideIt() throws Exception {
        var database = new MemoryMapper();
        try (var data = GameData.builder().repositories(database, List.of(Players.class, Items.class))
                .errorHandler(new ReportedFailures()).flushInterval(Duration.ofMinutes(1)).build()) {
            var players = data.repository(Players.class);
            var items = data.repository(Items.class);
            var key = GroupKeys.of(1L);
            database.put(Player.class, new Player(1, "ann"));
            database.put(Item.class, new Item(11, 1, 0, 7, 100));
            var player = players.get(1L);
            player.gold += 20;
            reloadBeforeAdd(players, 1L, () -> players.update(player), () -> players.get(1L));
            assertSame(player, players.get(1L));
            var item = items.get(key, 0);
            item.amount += 20;
            reloadBeforeAdd(items, key, () -> items.update(item), () -> items.getGroup(key));
            assertSame(item, items.get(key, 0));
            data.flush();
            players.update(1L, p -> p.gold++);
            items.update(key, 0, i -> i.amount++);
            data.flush();
            assertEquals(21L, database.rows(Player.class).getFirst().get("gold"));
            assertEquals(121, database.rows(Item.class).getFirst().get("amount"));
        }
    }

    @Test
    void aReloadDuringAGroupChangePreservesInsertsAndDeletes() throws Exception {
        var database = new MemoryMapper();
        try (var data = GameData.builder().repositories(database, List.of(Items.class))
                .errorHandler(new ReportedFailures()).flushInterval(Duration.ofMinutes(1)).build()) {
            var items = data.repository(Items.class);
            var key = GroupKeys.of(1L);
            database.put(Item.class, new Item(11, 1, 0, 7, 100));
            var old = items.get(key, 0);
            reloadBeforeAdd(items, key, () -> items.delete(old), () -> items.getGroup(key));
            data.flush();
            assertFalse(items.update(key, 0, item -> item.amount++));
            var inserted = new Item(12, 1, 0, 8, 1);
            reloadBeforeAdd(items, key, () -> items.insert(inserted), () -> items.getGroup(key));
            assertSame(inserted, items.get(key, 0));
            data.flush();
            var reloaded = new AtomicReference<Map<Integer, Item>>();
            reloadBeforeAdd(items, key, () -> items.deleteGroup(key), () -> reloaded.set(items.getGroup(key)));
            assertSame(reloaded.get(), items.getGroup(key));
            assertTrue(reloaded.get().isEmpty());
        }
    }

    private static Cache<?, ?> cache(Object repository) throws Exception {
        var field = repository.getClass().getSuperclass().getDeclaredField(repository instanceof Players ? "entities" : "groups");
        field.setAccessible(true);
        return (Cache<?, ?>) field.get(repository);
    }

    /** Pause after the cache hit, at the change set lock. Evict just the way expiry does, without a wall-clock delay. */
    private static void reloadBeforeAdd(Object repository, Object key, Runnable write, Runnable read) throws Exception {
        var changes = repository.getClass().getSuperclass().getDeclaredField("changes");
        changes.setAccessible(true);
        var segments = changes.getType().getDeclaredField("segments");
        segments.setAccessible(true);
        Object[] locks = (Object[]) segments.get(changes.get(repository));
        int hash = key.hashCode();
        var task = new FutureTask<Void>(write, null);
        var threads = ManagementFactory.getThreadMXBean();
        synchronized (locks[(hash ^ (hash >>> 16)) & (locks.length - 1)]) {
            Thread thread = Thread.ofPlatform().start(task);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (true) {
                var info = threads.getThreadInfo(thread.threadId());
                if (info != null && info.getLockOwnerId() == Thread.currentThread().threadId()) break;
                if (task.isDone() || System.nanoTime() >= deadline) throw new AssertionError("writer did not reach the change set");
                Thread.yield();
            }
            cache(repository).invalidateAll();
            read.run();
        }
        task.get(5, TimeUnit.SECONDS);
    }

    @Test
    void writesTheLastStateOfEveryRowWhileRoundsRun() throws Exception {
        MemoryMapper database = new MemoryMapper();
        ReportedFailures reported = new ReportedFailures();
        try (GameData data = GameData.builder().repositories(database, List.of(Players.class, Items.class)).errorHandler(reported)
                .flushInterval(Duration.ofMillis(5)).cacheExpire(Duration.ofSeconds(10)).writeThreads(2).build();
             ExecutorService threads = Executors.newFixedThreadPool(8)) {
            Players players = data.repository(Players.class);
            Items items = data.repository(Items.class);
            List<Future<?>> futures = new ArrayList<>();
            for (int index = 1; index <= PLAYERS; index++) {
                long id = index;
                futures.add(threads.submit(() -> {
                    Player player = players.getOrCreate(id, key -> new Player(key, "p" + key));
                    for (int change = 1; change <= CHANGES; change++) {
                        player.level = change;
                        if (change % 8 == 0) player.items.clear();
                        player.items.putAll(Map.of(change % 7, (long) change, 7, id));
                        players.update(player);
                        int slot = change % 5;
                        Item item = items.get(GroupKeys.of(id), slot);
                        if (item == null) items.insert(new Item(id * 1000 + change, id, slot, change, 1));
                        else if (change % 3 == 0) items.delete(item);
                        else items.update(GroupKeys.of(id), slot, it -> it.amount++);
                    }
                }));
            }
            for (Future<?> future : futures) future.get();
            data.flush();

            for (Map<String, Object> row : database.rows(Player.class)) {
                assertEquals(CHANGES, row.get("level"));
                assertEquals(players.get((Long) row.get("id")).items, row.get("items"));
            }
            assertEquals(0, data.stats().entities().stream().mapToLong(EntityStats::failures).sum());
            for (long id = 1; id <= PLAYERS; id++) {
                long playerId = id;
                List<List<Object>> stored = database.rows(Item.class).stream().filter(row -> row.get("playerId").equals(playerId))
                        .sorted(Comparator.comparing(row -> (Integer) row.get("slot")))
                        .map(row -> List.of(row.get("uid"), row.get("slot"), row.get("amount"))).toList();
                List<List<Object>> inMemory = items.getGroup(GroupKeys.of(id)).values().stream().sorted(Comparator.comparingInt(item -> item.slot))
                        .map(item -> List.<Object>of(item.uid, item.slot, item.amount)).toList();
                assertEquals(inMemory, stored);
            }
            assertEquals(PLAYERS, database.rows(Player.class).size());
            assertEquals(List.of(), reported.all());
        }
    }
}
