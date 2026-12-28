package cn.managame.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.Fixtures.Item;
import cn.managame.data.Fixtures.Items;
import cn.managame.data.Fixtures.Quest;
import cn.managame.data.Fixtures.Quests;
import cn.managame.data.Fixtures.ReportedFailures;
import cn.managame.data.spi.Change;
import cn.managame.data.spi.EntityType;
import java.net.ConnectException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class GroupRepositoryTest {
    private final MemoryMapper database = new MemoryMapper();
    private GameData data = start(Duration.ofMinutes(2));
    private Items items = data.repository(Items.class);

    private GameData start(Duration expire) {
        return GameData.builder().errorHandler(new ReportedFailures()).repositories(database, List.of(Items.class, Quests.class))
                .flushInterval(Duration.ofMinutes(1)).cacheExpire(expire).build();
    }

    private void restart(Duration expire) {
        data.close();
        data = start(expire);
        items = data.repository(Items.class);
    }

    @AfterEach
    void close() { data.close(); }

    /** The stored items as uid, slot and amount. */
    private List<List<Object>> rows() {
        return database.rows(Item.class).stream().map(row -> List.of(row.get("uid"), row.get("slot"), row.get("amount"))).toList();
    }

    @Test
    void updatesDoNotCountUnrelatedLoadsOrTheFirstLookupTwice() {
        items.insert(new Item(7, 1, 2, 1, 1));
        restart(Duration.ofMinutes(2));
        assertTrue(items.update(GroupKeys.of(1L), 2, row -> row.amount++));
        assertEquals(1, items.stats().cache().loadSuccessCount());
        assertTrue(items.update(GroupKeys.of(1L), 2, row -> items.getGroup(GroupKeys.of(2L))));
        assertEquals(2, items.stats().cache().loadSuccessCount());
    }

    @Test
    void clearingAnOnDemandGroupDoesNotCountAsAnotherLoad() {
        var group = GroupKeys.of(1L);
        for (int i = 0; i < 3; i++) {
            items.insert(new Item(7, 1, 2, 1, 1));
            data.flush();
            items.deleteGroup(group);
            assertTrue(items.getGroup(group).isEmpty());
        }
        assertEquals(1, items.stats().cache().loadSuccessCount());
    }

    @Test
    void closeRefusesTheCallbackBeforeItChangesTheCachedRow() {
        var group = GroupKeys.of(1L);
        items.insert(new Item(7, 1, 2, 1, 1));
        data.close();
        assertThrows(IllegalStateException.class, () -> items.update(group, 2, row -> row.amount++));
        assertEquals(1, items.get(group, 2).amount);
        int loads = database.loads.get();
        var cold = GroupKeys.of(2L);
        assertThrows(IllegalStateException.class, () -> items.update(cold, 1, row -> row.amount++));
        assertThrows(IllegalStateException.class, () -> items.insert(new Item(8, 2, 1, 1, 1)));
        assertThrows(IllegalStateException.class, () -> items.delete(new Item(8, 2, 1, 1, 1)));
        assertThrows(IllegalStateException.class, () -> items.deleteGroup(cold));
        assertEquals(loads, database.loads.get());
    }

    @Test
    void changingKeysInACallbackRestoresTheOriginalSlotEvenIfTheCallbackThrows() {
        var group = GroupKeys.of(1L);
        var item = new Item(7, 1, 2, 1, 1);
        items.insert(item);
        data.flush();
        assertThrows(IllegalArgumentException.class, () -> items.update(group, 2, row -> {
            row.playerId = 3;
            row.slot = 4;
        }));
        assertEquals(1, item.playerId);
        assertEquals(2, item.slot);
        assertSame(item, items.get(group, 2));
        assertEquals(0, items.stats().waiting());
        var quests = data.repository(Quests.class);
        var quest = new Quest(8, 1, 2, 3, 4);
        quests.insert(quest);
        assertThrows(IllegalStateException.class, () -> quests.update(GroupKeys.of(1L, 2), "3:4", row -> {
            row.id = row.playerId = row.kind = row.questId = row.step = 0;
            throw new IllegalStateException();
        }));
        assertEquals(List.of(8L, 1L, 2, 3, 4), List.of(quest.id, quest.playerId, quest.kind, quest.questId, quest.step));
    }

    @Test
    void requiresNonzeroIdsEvenForAnEmptyGroupButAllowsZeroGroupAndMapKeys() {
        var invalid = new Item(0, 0, 0, 1, 1);
        assertThrows(IllegalArgumentException.class, () -> items.insert(invalid));
        assertThrows(IllegalArgumentException.class, () -> items.update(invalid));
        assertThrows(IllegalArgumentException.class, () -> items.delete(invalid));
        var valid = new Item(7, 0, 0, 1, 1);
        items.insert(valid);
        assertSame(valid, items.get(GroupKeys.of(0L), 0));
        data.flush();
        assertThrows(IllegalArgumentException.class, () -> items.update(GroupKeys.of(0L), 0, row -> row.uid = 0));
        assertEquals(7, items.get(GroupKeys.of(0L), 0).uid);
    }

    @Test
    void aGroupLoadCannotPutTheSameIdInTwoSlots() {
        var duplicate = new MemoryMapper() {
            @Override public List<Object> loadGroup(EntityType type, GroupKeys key) {
                return List.of(new Item(7, 1, 10, 1, 1), new Item(7, 1, 11, 1, 2));
            }
        };
        try (var game = GameData.builder().repositories(duplicate, List.of(Items.class)).errorHandler(new ReportedFailures()).build()) {
            var bag = game.repository(Items.class);
            var failure = assertThrows(DataException.class, () -> bag.getGroup(GroupKeys.of(1L)));
            assertTrue(failure.getMessage().contains("@Id 7"));
            assertEquals(0, bag.stats().waiting());
        }
    }

    @Test
    void aRejectedInsertInAnotherGroupCannotDeleteTheOriginalRow() {
        database.put(Item.class, new Item(7, 1, 1, 1, 1));
        var duplicate = new Item(7, 2, 2, 1, 1);
        items.insert(duplicate);
        items.insert(new Item(8, 2, 1, 1, 1));
        assertThrows(DataException.class, data::flush);
        assertThrows(IllegalStateException.class, () -> items.update(GroupKeys.of(2L), 2, row -> row.amount++));
        assertThrows(IllegalStateException.class, () -> items.delete(duplicate));
        assertThrows(IllegalStateException.class, () -> items.deleteGroup(GroupKeys.of(2L)));
        assertEquals(0, items.stats().waiting());
        assertEquals(1, duplicate.amount);
        assertTrue(items.update(GroupKeys.of(2L), 1, row -> row.amount++));
        data.flush();
        assertEquals(2, database.rows(Item.class).size());
    }

    @Test
    void aMapperCannotPutAnotherGroupsRowsInTheCacheOrDeleteThem() {
        var wrong = new MemoryMapper() {
            @Override public List<Object> loadGroup(EntityType type, GroupKeys key) {
                return List.of(new Item(42, 2, 1, 7, 1));
            }
        };
        try (var game = GameData.builder().repositories(wrong, List.of(Items.class)).errorHandler(new ReportedFailures()).build()) {
            var repo = game.repository(Items.class);
            var key = GroupKeys.of(1L);
            assertThrows(DataException.class, () -> repo.getGroup(key));
            assertThrows(DataException.class, () -> repo.deleteGroup(key));
            game.flush();
            assertEquals(0, wrong.writes.get());
        }
    }

    @Test
    void removesAllSlotsOfALargeGroupAndLeavesTheOthers() {
        var group = GroupKeys.of(7L);
        for (int slot = 0; slot < 2048; slot++) items.insert(new Item(slot + 1, 7, slot, 1, 1));
        items.insert(new Item(3000, 8, 1, 1, 1));
        data.flush();
        var live = items.getGroup(group);
        items.deleteGroup(group);
        assertTrue(live.isEmpty());
        assertTrue(items.getGroup(group).isEmpty());
        data.flush();
        assertEquals(List.of(List.of(3000L, 1, 1)), rows());
    }

    @Test
    void aRejectedDeleteDoesNotBlockOtherIdsAndARepeatedMapKeyFailsOnLoad() {
        List<Object> attempted = new ArrayList<>();
        MemoryMapper storage = new MemoryMapper() {
            boolean rejectDelete = true;
            @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch)
                    throws ConnectException, InterruptedException {
                if (operation == DataOperation.DELETE && rejectDelete) {
                    rejectDelete = false;
                    throw new IllegalStateException("delete refused");
                }
                if (operation == DataOperation.INSERT) for (Change row : batch) attempted.add(row.id());
                super.write(type, operation, batch);
            }
        };
        ReportedFailures failures = new ReportedFailures();
        try (GameData other = GameData.builder().repositories(storage, List.of(Items.class)).errorHandler(failures)
                .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofNanos(1)).build()) {
            Items bag = other.repository(Items.class);
            storage.put(Item.class, new Item(1, 7, 1, 100, 1));
            bag.delete(bag.get(GroupKeys.of(7L), 1));
            bag.insert(new Item(1, 8, 1, 100, 1)); // same id
            bag.insert(new Item(2, 7, 1, 101, 1)); // same slot
            bag.insert(new Item(3, 9, 1, 102, 1)); // independent
            assertThrows(DataException.class, other::flush);
            assertTrue(attempted.contains(1L));
            assertEquals(List.of(1L, 2L, 3L), storage.rows(Item.class).stream().map(row -> row.get("uid")).sorted().toList());
            assertEquals(0, other.stats().entities().getFirst().waiting());
            other.flush();
            assertEquals(2, failures.all().size());
            GroupKeys group = GroupKeys.of(7L);
            assertThrows(DataException.class, () -> bag.getGroup(group));
        }
    }

    @Test
    void repeatedDeleteCannotRemoveAnotherItemInTheSameSlot() {
        GroupKeys key = GroupKeys.of(7L);
        database.put(Item.class, new Item(101, 7, 1, 100, 1));
        Item old = items.get(key, 1);
        items.delete(old);
        Item replacement = new Item(202, 7, 1, 200, 3);
        items.insert(replacement);
        items.delete(old);
        assertSame(replacement, items.get(key, 1));
        data.flush();
        assertEquals(List.of(List.of(202L, 1, 3)), rows());
        items.delete(new Item(202, 7, 1, 200, 3));
        data.flush();
        assertTrue(rows().isEmpty());
    }

    @Test
    void loadsAGroupWithOneQuery() {
        database.put(Item.class, new Item(1, 100, 0, 5001, 1));
        database.put(Item.class, new Item(2, 100, 1, 5002, 3));
        database.put(Item.class, new Item(3, 200, 0, 5001, 9));
        Map<Integer, Item> bag = items.getGroup(GroupKeys.of(100L));
        assertEquals(Set.of(0, 1), bag.keySet());
        assertEquals(3, bag.get(1).amount);
        assertSame(bag.get(0), items.get(GroupKeys.of(100L), 0));
        assertTrue(items.getGroup(GroupKeys.of(300L)).isEmpty());
    }

    @Test
    void writesChangesOfAGroup() {
        database.put(Item.class, new Item(1, 100, 0, 5001, 1));
        items.insert(new Item(2, 100, 1, 5002, 1));   // loads the group first
        assertEquals(2, items.getGroup(GroupKeys.of(100L)).size());
        assertThrows(IllegalStateException.class, () -> items.insert(new Item(3, 100, 1, 5003, 1)));
        assertTrue(items.update(GroupKeys.of(100L), 0, item -> item.amount = 7));
        assertFalse(items.update(GroupKeys.of(100L), 9, item -> item.amount = 7));
        items.delete(items.get(GroupKeys.of(100L), 1));
        data.flush();
        assertEquals(List.of(List.of(1L, 0, 7)), rows());

        items.deleteGroup(GroupKeys.of(100L));
        assertTrue(items.getGroup(GroupKeys.of(100L)).isEmpty());
        data.flush();
        assertEquals(List.of(), rows());
    }

    @Test
    void refusesAnUpdateOfAnotherEntityAtTheSameMapKey() {
        items.insert(new Item(1, 100, 0, 5001, 1));
        assertThrows(IllegalStateException.class, () -> items.update(new Item(2, 100, 0, 5001, 1)));
        assertThrows(IllegalStateException.class, () -> items.update(new Item(3, 100, 5, 5001, 1)));
    }

    @Test
    void loadsAGroupOnceForThreadsAskingAtOnce() throws Exception {
        database.put(Item.class, new Item(1, 100, 0, 5001, 1));
        database.loadGate = new CountDownLatch(1);
        List<Future<Map<Integer, Item>>> asked = new ArrayList<>();
        try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 8; i++) asked.add(threads.submit(() -> items.getGroup(GroupKeys.of(100L))));
            while (database.loads.get() == 0) Thread.onSpinWait();
            Thread.sleep(50);   // the others ask while the first load waits at the gate
            database.loadGate.countDown();
            Item first = asked.getFirst().get().get(0);
            for (Future<Map<Integer, Item>> bag : asked) assertSame(first, bag.get().get(0));
        }
        assertEquals(1, database.loads.get());
    }

    @Test
    void aSecondSlotAndAnUpdateDuringTheFirstInsertBothReachTheNextRound() throws Exception {
        GroupKeys group = GroupKeys.of(100L);
        items.insert(new Item(7, 100, 1, 5001, 1));
        database.writeGate = new CountDownLatch(1);
        try (var thread = Executors.newSingleThreadExecutor()) {
            Future<?> flush = thread.submit(data::flush);
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (database.writes.get() == 0 && System.nanoTime() < deadline) Thread.sleep(1);
                assertEquals(1, database.writes.get());
                assertTrue(items.update(group, 1, row -> row.amount++));
                items.insert(new Item(8, 100, 2, 5002, 3));
            } finally {
                database.writeGate.countDown();
            }
            flush.get(5, TimeUnit.SECONDS);
        }
        assertEquals(List.of(List.of(7L, 1, 1)), rows());
        assertEquals(2, items.stats().waiting());
        data.flush();
        assertEquals(List.of(List.of(7L, 1, 2), List.of(8L, 2, 3)), rows());
        assertEquals(0, items.stats().waiting());
    }

    @Test
    void reloadingAGroupFollowsACancelledInsertAndANewItemAtTheSameSlot() {
        restart(Duration.ofNanos(1));
        GroupKeys group = GroupKeys.of(100L);
        Item cancelled = new Item(6, 100, 1, 5000, 1);
        items.insert(cancelled);
        items.delete(cancelled);
        assertEquals(0, items.stats().waiting());
        assertTrue(items.getGroup(group).isEmpty());

        database.put(Item.class, new Item(7, 100, 1, 5001, 1));
        items.delete(items.get(group, 1));
        assertTrue(items.getGroup(group).isEmpty());
        Item replacement = new Item(8, 100, 1, 5002, 1);
        items.insert(replacement);
        assertTrue(items.update(group, 1, item -> item.amount++));
        assertSame(replacement, items.get(group, 1));
        assertEquals(2, items.stats().waiting());
        data.flush();
        assertEquals(0, items.stats().waiting());
        assertEquals(List.of(List.of(8L, 1, 2)), rows());
    }

    @Test
    void anExpiredGroupComesBackWithItsUnwrittenChanges() {
        restart(Duration.ofNanos(1));
        database.put(Item.class, new Item(1, 100, 0, 5001, 1));
        database.put(Item.class, new Item(2, 100, 1, 5002, 1));
        Item updated = items.get(GroupKeys.of(100L), 1);
        updated.amount = 5;
        items.update(updated);
        items.delete(items.get(GroupKeys.of(100L), 0));
        Item inserted = new Item(3, 100, 0, 5003, 1);
        items.insert(inserted);

        int loads = database.loads.get();
        Map<Integer, Item> bag = items.getGroup(GroupKeys.of(100L));
        assertEquals(loads + 1, database.loads.get());
        assertSame(inserted, bag.get(0));
        assertSame(updated, bag.get(1));
        data.flush();
        assertEquals(List.of(List.of(2L, 1, 5), List.of(3L, 0, 1)), rows());
    }

    @Test
    void anItemMovedToAnotherSlotComesBackAtItsNewSlot() {
        restart(Duration.ofNanos(1));
        database.put(Item.class, new Item(1, 100, 0, 5001, 1));
        Item item = items.get(GroupKeys.of(100L), 0);
        items.delete(item);
        item.slot = 3;
        items.insert(item);   // the same uid at another slot, before a round wrote either change

        Map<Integer, Item> bag = items.getGroup(GroupKeys.of(100L));
        assertEquals(Set.of(3), bag.keySet(), "at its new slot only, not where the database still has it");
        assertSame(item, bag.get(3));
        data.flush();
        assertEquals(List.of(List.of(1L, 3, 1)), rows());
    }

    @Test
    void anItemMovedToAnotherGroupWithItsIdIsInThatGroupOnly() {
        restart(Duration.ofNanos(1));
        database.put(Item.class, new Item(1, 100, 0, 5001, 1));
        Item item = items.get(GroupKeys.of(100L), 0);
        items.delete(item);
        Item copy = new Item(item.uid, 200, item.slot, item.configId, item.amount);
        items.insert(copy);

        assertTrue(items.getGroup(GroupKeys.of(100L)).isEmpty());
        assertSame(copy, items.get(GroupKeys.of(200L), 0));
        data.flush();
        assertEquals(List.of(200L), database.rows(Item.class).stream().map(row -> row.get("playerId")).toList());
    }

    @Test
    void aCopiedItemCannotBeInsertedAheadOfItsEarlierDeleteDuringAFlush() throws Exception {
        GroupKeys from = GroupKeys.of(1L), to = GroupKeys.of(21L);
        database.put(Item.class, new Item(1, 1, 0, 5001, 3));
        database.put(Item.class, new Item(4, 1, 1, 5002, 4));
        Item first = items.get(from, 0), second = items.get(from, 1);
        items.insert(new Item(2, 2, 0, 5001, 1)); // something else starts the round
        items.insert(new Item(7, 85, 0, 5001, 1)); // same segment as 21, different group
        items.insert(new Item(8, 21, 3, 5001, 1));
        // Hold the writer between the source and destination segments (32 and 52).
        var changes = GroupRepository.class.getDeclaredField("changes");
        changes.setAccessible(true);
        var segments = changes.getType().getDeclaredField("segments");
        segments.setAccessible(true);
        Object[] locks = (Object[]) segments.get(changes.get(items));
        var flush = new FutureTask<Void>(data::flush, null);
        synchronized (locks[40]) {
            Thread writer = Thread.ofPlatform().start(flush);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (writer.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.sleep(1);
            assertEquals(Thread.State.BLOCKED, writer.getState());
            items.delete(first);
            items.insert(new Item(first.uid, 21, 0, first.configId, first.amount));
            items.delete(second);
            items.insert(new Item(5, 21, 1, second.configId, second.amount));
        }
        flush.get(5, TimeUnit.SECONDS);
        assertEquals(Set.of(1L, 2L, 4L, 7L, 8L), database.rows(Item.class).stream()
                .map(row -> row.get("uid")).collect(java.util.stream.Collectors.toSet()));
        data.flush();
        restart(Duration.ofMinutes(2));
        assertTrue(items.getGroup(from).isEmpty());
        assertEquals(1, items.get(to, 0).uid);
        assertEquals(5, items.get(to, 1).uid);
        assertEquals(4, items.get(to, 1).amount);
    }

    /** Three items of one bag, each moved to the next one's slot before a round wrote any of it. */
    private static void tradeSlots(Items items, long playerId) {
        Map<Integer, Item> bag = items.getGroup(GroupKeys.of(playerId));
        Item first = bag.get(0), second = bag.get(1), third = bag.get(2);
        for (Item item : List.of(first, second, third)) items.delete(item);
        first.slot = 1;
        second.slot = 2;
        third.slot = 0;
        for (Item item : List.of(first, second, third)) items.insert(item);
    }

    @Test
    void independentReplacementsRespectBatchSizeAndIsolateOneBadRow() {
        List<Integer> sizes = new ArrayList<>();
        MemoryMapper stored = new MemoryMapper() {
            @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch)
                    throws ConnectException, InterruptedException {
                sizes.add(batch.size());
                super.write(type, operation, batch);
            }
        };
        ReportedFailures failures = new ReportedFailures();
        try (GameData small = GameData.builder().errorHandler(failures).repositories(stored, List.of(Items.class))
                .flushInterval(Duration.ofMinutes(1)).batchSize(2).cacheExpire(Duration.ofNanos(1)).build()) {
            Items bag = small.repository(Items.class);
            GroupKeys key = GroupKeys.of(100L);
            for (int i = 1; i <= 6; i++) stored.put(Item.class, new Item(i, 100, i, 1, 1));
            stored.badRows = entity -> ((Item) entity).amount < 0;
            for (int i = 1; i <= 6; i++) {
                bag.delete(bag.get(key, i));
                bag.insert(new Item(i, 100, i, 1, i == 4 ? -1 : 2));
            }
            assertThrows(DataException.class, small::flush);
            assertEquals(List.of(1, 1, 2, 2, 2), sizes.stream().sorted().toList());
            assertEquals(1, failures.all().size());
            assertEquals(4, ((Item) failures.all().getFirst().value()).uid);
            for (int i = 1; i <= 6; i++) assertEquals(i == 4 ? 1 : 2, bag.get(key, i).amount);
        }
    }

    @Test
    void splitsReplacementsAtTheBatchLimitEvenWithinOneGroup() {
        MemoryMapper stored = new MemoryMapper();
        try (GameData twoABatch = GameData.builder().errorHandler(new ReportedFailures())
                .repositories(stored, List.of(Items.class))
                .flushInterval(Duration.ofMinutes(1)).batchSize(2).build()) {
            for (long uid = 1; uid <= 3; uid++) stored.put(Item.class, new Item(uid, 100, (int) uid - 1, 5001, 1));
            tradeSlots(twoABatch.repository(Items.class), 100);
            twoABatch.flush();
            assertEquals(2, stored.writes.get());
        }
        assertEquals(List.of(List.of(1L, 1), List.of(2L, 2), List.of(3L, 0)),
                stored.rows(Item.class).stream().map(row -> List.of(row.get("uid"), row.get("slot"))).sorted(java.util.Comparator.comparing(row -> (Long) row.get(0))).toList());
    }

    @Test
    void retriesEachReplacementOnceAfterARejectedBatch() {
        MemoryMapper stored = new MemoryMapper();
        ReportedFailures reported = new ReportedFailures();
        try (GameData oneBatch = GameData.builder().errorHandler(reported).repositories(stored, List.of(Items.class))
                .flushInterval(Duration.ofMinutes(1)).build()) {
            Items bags = oneBatch.repository(Items.class);
            for (long uid = 1; uid <= 3; uid++) stored.put(Item.class, new Item(uid, 100, (int) uid - 1, 5001, 1));
            stored.put(Item.class, new Item(9, 200, 0, 5001, 1));
            stored.badRows = entity -> ((Item) entity).amount < 0;
            tradeSlots(bags, 100);
            Item refused = bags.get(GroupKeys.of(200L), 0);
            bags.delete(refused);
            refused.amount = -1;
            bags.insert(refused);   // a replacement the database refuses, in the batch of the three

            assertThrows(DataException.class, oneBatch::flush);
            assertEquals(5, stored.writes.get(), "one batch followed by four single writes");
            assertEquals(1, reported.all().size());
            assertSame(refused, reported.all().getFirst().value());
        }
        assertEquals(List.of(List.of(1L, 1), List.of(2L, 2), List.of(3L, 0), List.of(9L, 0)),
                stored.rows(Item.class).stream().map(row -> List.of(row.get("uid"), row.get("slot"))).sorted(java.util.Comparator.comparing(row -> (Long) row.get(0))).toList());
    }

    @Test
    void keysGroupsAndEntitiesBySeveralFields() {
        Quests quests = data.repository(Quests.class);
        Quest done = new Quest(1, 100, 1, 7, 1);
        done.progress = 10;
        database.put(Quest.class, done);
        database.put(Quest.class, new Quest(2, 100, 1, 7, 2));
        database.put(Quest.class, new Quest(3, 100, 2, 7, 1));
        Map<String, Quest> group = quests.getGroup(GroupKeys.of(100L, 1));
        assertEquals(Set.of("7:1", "7:2"), group.keySet());
        assertEquals(10, quests.get(GroupKeys.of(100L, 1), MapKeys.of(7, 1)).progress);
        quests.insert(new Quest(4, 100, 1, 8, 1));
        assertEquals(3, group.size(), "the view is live");
        assertNull(quests.get(GroupKeys.of(100L, 2), MapKeys.of(7, 2)));
    }

    @Test
    void aFlushDuringAnInvalidCallbackKeepsEveryRecordedKeyComponent() {
        var quests = data.repository(Quests.class);
        var group = GroupKeys.of(100L, 1);
        quests.insert(new Quest(1, 100, 1, 7, 2));
        assertThrows(IllegalArgumentException.class, () -> quests.update(group, MapKeys.of(7, 2), row -> {
            row.playerId = 200;
            row.kind = 3;
            row.questId = 8;
            row.step = 4;
            row.progress = 10;
            data.flush();
        }));
        assertEquals(List.of(Map.of("id", 1L, "playerId", 100L, "kind", 1, "questId", 7, "step", 2, "progress", 10)),
                database.rows(Quest.class));
    }

    @Test
    void singleAndCompositeGroupKeysKeepComponentTypesAndArrayHashes() {
        GroupKeys single = GroupKeys.of(1234L);
        assertEquals(single, GroupKeys.of(new Object[]{1234L}));
        assertEquals(List.of(1234L).hashCode(), single.hashCode());
        assertEquals("[1234]", single.toString());
        assertEquals(1, single.size());
        assertEquals(1234L, single.valueAt(0));
        assertThrows(IndexOutOfBoundsException.class, () -> single.valueAt(-1));
        assertThrows(IndexOutOfBoundsException.class, () -> single.valueAt(1));
        assertThrows(NullPointerException.class, () -> GroupKeys.of((Object) null));
        assertFalse(single.equals(GroupKeys.of(1234)));
        GroupKeys pair = GroupKeys.of(0, 0);
        GroupKeys collision = GroupKeys.of(930);
        assertEquals(pair.hashCode(), collision.hashCode());
        assertFalse(pair.equals(collision));
        assertFalse(collision.equals(pair));
        assertEquals(pair, GroupKeys.of(0, 0));
        assertEquals("[0, 0]", pair.toString());
    }

    @Test
    void compositeMapKeysUseSignedDecimalForEveryIntegralType() {
        assertEquals("-9223372036854775808:-2147483648:-32768:-128:0:x:9223372036854775807",
                MapKeys.of(Long.MIN_VALUE, Integer.MIN_VALUE, Short.MIN_VALUE, Byte.MIN_VALUE, 0, "x", Long.MAX_VALUE));
        assertThrows(IllegalArgumentException.class, () -> MapKeys.of(1, 2.0));
        assertThrows(IllegalArgumentException.class, () -> MapKeys.of(1, new java.util.concurrent.atomic.AtomicLong(2)));
    }

    @Test
    void compositeMapKeysKeepEmptyParts() {
        assertEquals(":axe", MapKeys.of("", "axe"));
        assertEquals("::1:", MapKeys.of("", "", 1, ""));
        assertEquals(":", MapKeys.of("", ""));
    }

    @Test
    void sequentialInsertsCheckTheSlotAfterExpiryBeforeAndAfterFlush() {
        var storage = new MemoryMapper();
        try (var other = GameData.builder().repositories(storage, List.of(Items.class)).errorHandler(new ReportedFailures())
                .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofNanos(1)).build()) {
            var bag = other.repository(Items.class);
            var first = new Item(1, 7, 1, 100, 1);
            var next = new Item(2, 7, 1, 101, 1);
            bag.insert(first);
            assertThrows(IllegalStateException.class, () -> bag.insert(next));
            other.flush();
            assertThrows(IllegalStateException.class, () -> bag.insert(next));
            bag.delete(bag.get(GroupKeys.of(7L), 1));
            bag.insert(next);
            other.flush();
            assertEquals(2L, bag.get(GroupKeys.of(7L), 1).uid);
            assertEquals(1, storage.rows(Item.class).size());
        }
    }

    @Test
    @SuppressWarnings({"rawtypes", "unchecked"})
    void checksKeyTypes() {
        assertThrows(IllegalArgumentException.class, () -> items.getGroup(GroupKeys.of(100)));
        assertThrows(IllegalArgumentException.class, () -> items.getGroup(GroupKeys.of(100L, 1)));
        assertThrows(IllegalArgumentException.class, () -> ((GroupRepository) items).get(GroupKeys.of(100L), 0L));
        assertThrows(IllegalArgumentException.class, () -> MapKeys.of(7));
        assertThrows(IllegalArgumentException.class, () -> MapKeys.of("a:b", 1));
    }

    @Test
    void waitsForTheOldSlotToBeFreedBeforeInsertingItsNewItem() {
        List<DataOperation> operations = new ArrayList<>();
        MemoryMapper storage = new MemoryMapper() {
            @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch)
                    throws ConnectException, InterruptedException {
                operations.add(operation);
                if (operations.size() == 1) throw new ConnectException();
                super.write(type, operation, batch);
            }
        };
        ReportedFailures failures = new ReportedFailures();
        try (GameData other = GameData.builder().repositories(storage, List.of(Items.class)).errorHandler(failures)
                .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofNanos(1)).build()) {
            Items bag = other.repository(Items.class);
            GroupKeys group = GroupKeys.of(7L);
            storage.put(Item.class, new Item(1, 7, 1, 100, 1));
            bag.delete(bag.get(group, 1));
            bag.insert(new Item(2, 7, 1, 101, 1));
            bag.insert(new Item(3, 7, 2, 102, 1));
            other.flush();
            assertEquals(List.of(DataOperation.DELETE, DataOperation.DELETE, DataOperation.INSERT), operations);
            assertEquals(List.of(), failures.all());
            assertEquals(2, bag.get(group, 1).uid);
            assertEquals(3, bag.get(group, 2).uid);
        }
    }
}
