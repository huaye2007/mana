package cn.managame.data;

import static cn.managame.FrameworkErrorCodes.DATA_SAVE_FAILED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.Fixtures.Player;
import cn.managame.data.Fixtures.Players;
import cn.managame.data.Fixtures.ReportedFailures;
import cn.managame.data.spi.Change;
import cn.managame.data.spi.DelegatingEntityMapper;
import cn.managame.data.spi.EntityType;
import cn.managame.data.spi.InsertFailureException;
import cn.managame.data.spi.UnknownWriteResultException;
import java.net.ConnectException;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** What writing does when the database cannot be reached, refuses every write, loses an acknowledgement, or refuses a row. */
class FailureTest {
    private final MemoryMapper database = new MemoryMapper();
    private final ReportedFailures reported = new ReportedFailures();
    private final GameData data = GameData.builder().repositories(database, List.of(Players.class)).errorHandler(reported)
            .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofMinutes(2)).shutdownTimeout(Duration.ZERO).build();
    private final Players players = data.repository(Players.class);

    @AfterEach
    void close() {
        database.unreachable = false;
        database.readOnly = false;
        try {
            data.close();
        } catch (DataException e) {
            // a test that leaves changes unwritten on purpose
        }
    }

    private List<Object> names() { return database.rows(Player.class).stream().map(row -> row.get("name")).toList(); }

    @Test
    void aMixedRoundWritesEachRowOnceInOperationOrder() {
        List<DataOperation> operations = new ArrayList<>();
        var mapper = new DelegatingEntityMapper(database) {
            @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch) throws Exception {
                operations.add(operation);
                super.write(type, operation, batch);
            }
        };
        try (var game = GameData.builder().repositories(mapper, List.of(Players.class)).errorHandler(reported)
                .flushInterval(Duration.ofHours(1)).build()) {
            var repo = game.repository(Players.class);
            for (long i = 1; i <= 3; i++) database.put(Player.class, new Player(i, "old"));
            repo.update(1L, row -> row.level++);
            repo.insert(new Player(4, "new"));
            repo.delete(2L);
            repo.insert(new Player(2, "replacement"));
            repo.delete(3L);
            game.flush();
            assertEquals(List.of(DataOperation.DELETE, DataOperation.DELETE_INSERT, DataOperation.INSERT, DataOperation.UPDATE), operations);
            assertEquals(4, game.stats().entities().getFirst().written());
            assertEquals(0, game.stats().entities().getFirst().waiting());
        }
    }

    @Test
    void neverReplaysAnInsertWithAnUnknownResult() {
        var calls = new ArrayList<String>();
        var mapper = new DelegatingEntityMapper(new MemoryMapper()) {
            @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch) {
                calls.add("insert");
                throw new InsertFailureException(new UnknownWriteResultException(new ConnectException()), 0,
                        () -> calls.add("retry"), i -> calls.add("row"));
            }
        };
        try (var game = GameData.builder().repositories(mapper, List.of(Players.class)).errorHandler(reported)
                .flushInterval(Duration.ofHours(1)).build()) {
            var repo = game.repository(Players.class);
            repo.insert(new Player(1, "first"));
            repo.insert(new Player(2, "second"));
            assertThrows(DataException.class, game::flush);
            assertEquals(List.of("insert"), calls);
            assertEquals(2, reported.all().size());
            assertInstanceOf(UnknownWriteResultException.class, reported.all().getFirst().cause());
        }
    }

    @Test
    void dropsARowItsDataBreaksAndWritesTheOthers() {
        database.badRows = entity -> ((Player) entity).name.length() > 8;
        players.insert(new Player(1, "ann"));
        Player longName = new Player(2, "a name longer than eight");
        players.insert(longName);
        players.insert(new Player(3, "cid"));
        DataException failure = assertThrows(DataException.class, data::flush);
        assertEquals(DATA_SAVE_FAILED, failure.errorCode());
        assertEquals(List.of("ann", "cid"), names());
        assertEquals(1, reported.all().size());
        DataFailure failed = reported.all().getFirst();
        assertSame(longName, failed.value());
        assertEquals(DataOperation.INSERT, failed.operation());
        assertInstanceOf(IllegalArgumentException.class, failed.cause());
    }

    @Test
    void retriesAConnectionFailureOnceThenReportsTheWholeBatch() {
        players.insert(new Player(1, "ann"));
        players.insert(new Player(2, "bob"));
        database.unreachable = true;
        assertThrows(DataException.class, data::flush);
        assertEquals(2, database.writes.get());
        assertEquals(2, reported.all().size());
        assertEquals(0, data.stats().entities().getFirst().waiting());
        database.unreachable = false;
        players.insert(new Player(3, "cid"));
        data.flush();
        assertEquals(List.of("cid"), names());
    }

    @Test
    void anUnconfirmedInsertIsNeitherSplitNorReplaced() {
        players.insert(new Player(1, "ann"));
        players.insert(new Player(2, "bob"));
        database.failAfterNextWrite = true;
        assertThrows(DataException.class, data::flush);
        data.flush();
        assertEquals(1, database.writes.get());
        assertEquals(List.of("ann", "bob"), names());
        assertEquals(2, reported.all().size());
        assertInstanceOf(UnknownWriteResultException.class, reported.all().getFirst().cause());
    }

    @Test
    void aFailedInsertReportsItsRecordedIdEvenIfTheLiveEntityChanged() {
        database.readOnly = true;
        var row = new Player(7, "original");
        players.insert(row);
        row.id = 99;
        assertThrows(DataException.class, data::flush);
        assertEquals(7L, reported.all().getFirst().value());
    }

    @Test
    void aRejectedRowWithoutAnIdConflictCanBeCorrected() {
        players.insert(new Player(1, "ok"));
        data.flush();
        assertEquals(0, database.loads.get());
        database.badRows = row -> ((Player) row).name.length() > 8;
        players.insert(new Player(2, "a long name"));
        assertThrows(DataException.class, data::flush);
        assertEquals(1, database.loads.get());
        players.delete(2L);
        players.insert(new Player(2, "fixed"));
        data.flush();
        assertEquals(List.of("ok", "fixed"), names());
    }

    @Test
    void aFailedConflictCheckCannotAuthorizeAnotherWrite() {
        var store = new MemoryMapper() {
            @Override public Object load(EntityType type, Object id) throws ConnectException {
                throw new ConnectException("cannot check the existing id");
            }
        };
        try (var game = GameData.builder().repositories(store, List.of(Players.class)).errorHandler(reported)
                .flushInterval(Duration.ofHours(1)).build()) {
            var users = game.repository(Players.class);
            store.put(Player.class, new Player(7, "stored"));
            users.insert(new Player(7, "duplicate"));
            assertThrows(DataException.class, game::flush);
            assertInstanceOf(ConnectException.class, reported.all().getFirst().cause().getSuppressed()[0]);
            assertThrows(IllegalStateException.class, () -> users.delete(7L));
            assertEquals(0, users.stats().waiting());
        }
    }

    @Test
    void changesDuringARejectedInsertCannotReplaceOrDeleteAnExistingRow() throws Exception {
        database.put(Player.class, new Player(1, "ann"));
        database.put(Player.class, new Player(2, "bob"));
        changePlayersDuringFailedInsert();
        assertEquals(1, data.stats().entities().getFirst().waiting());
        assertThrows(DataException.class, data::flush);
        assertEquals(List.of("ann", "bob"), names());
        assertEquals(List.of(DataOperation.INSERT, DataOperation.INSERT, DataOperation.INSERT),
                reported.all().stream().map(DataFailure::operation).toList());
    }

    @Test
    void changesDuringAnUnconfirmedInsertAreStillWritten() throws Exception {
        database.failAfterNextWrite = true;
        changePlayersDuringFailedInsert();
        assertEquals(2, reported.all().size());
        assertEquals(2, data.stats().entities().getFirst().waiting());
        data.flush();
        assertEquals(List.of("changed"), names());
    }

    private enum Replacement { COMMITTED, UNKNOWN, REJECTED, REPLACED_AGAIN }

    @Test
    void aChangeDuringAReplacementDoesNotRepeatACommittedDelete() throws Exception {
        checkReplacement(Replacement.COMMITTED, DataOperation.UPDATE);
        checkReplacement(Replacement.UNKNOWN, DataOperation.UPDATE);
        checkReplacement(Replacement.REJECTED, DataOperation.DELETE_INSERT);
        checkReplacement(Replacement.REPLACED_AGAIN, DataOperation.DELETE_INSERT);
    }

    private void checkReplacement(Replacement scenario, DataOperation expected) throws Exception {
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var operations = new ArrayList<DataOperation>();
        var stored = new MemoryMapper();
        var mapper = new DelegatingEntityMapper(stored) {
            @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch) throws Exception {
                operations.add(operation);
                if (operations.size() == 1) {
                    entered.countDown();
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
                    if (scenario == Replacement.REJECTED) throw new IllegalArgumentException("rejected");
                    stored.failAfterNextWrite = scenario == Replacement.UNKNOWN;
                }
                super.write(type, operation, batch);
            }
        };
        try (var game = GameData.builder().repositories(mapper, List.of(Players.class)).errorHandler(new ReportedFailures())
                .flushInterval(Duration.ofHours(1)).build();
             var thread = Executors.newSingleThreadExecutor()) {
            var rows = game.repository(Players.class);
            stored.put(Player.class, new Player(1, "old"));
            rows.delete(1L);
            rows.insert(new Player(1, "new"));
            var flush = thread.submit(() -> {
                if (scenario == Replacement.REJECTED || scenario == Replacement.UNKNOWN) assertThrows(DataException.class, game::flush);
                else game.flush();
            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                rows.update(1L, player -> player.gold++);
                if (scenario == Replacement.REPLACED_AGAIN) {
                    rows.delete(1L);
                    rows.insert(new Player(1, "again"));
                }
            } finally {
                resume.countDown();
            }
            flush.get(5, TimeUnit.SECONDS);
            game.flush();
            assertEquals(List.of(DataOperation.DELETE_INSERT, expected), operations, scenario.name());
            assertEquals(scenario == Replacement.REPLACED_AGAIN ? "again" : "new", stored.rows(Player.class).getFirst().get("name"));
        }
    }

    private void changePlayersDuringFailedInsert() throws Exception {
        Player first = new Player(1, "other");
        players.insert(first);
        players.insert(new Player(2, "other"));
        database.writeGate = new CountDownLatch(1);
        try (ExecutorService thread = Executors.newSingleThreadExecutor()) {
            Future<?> flush = thread.submit(() -> assertThrows(DataException.class, data::flush));
            try {
                while (database.writes.get() == 0) Thread.onSpinWait();
                first.name = "changed";
                players.update(first);
                players.delete(2L);
            } finally {
                database.writeGate.countDown();
            }
            flush.get();
        }
    }

    @Test
    void replaysAnIdempotentBatchThatPartiallySucceededWithoutATransaction() {
        var stored = new MemoryMapper();
        var mapper = new DelegatingEntityMapper(stored) {
            @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch) {
                for (Change row : batch) {
                    if (row.id().equals(2L)) throw new IllegalArgumentException("bad row");
                    stored.put(Player.class, row.entity()); // upsert immediately, no rollback
                }
            }
        };
        try (var other = GameData.builder().repositories(mapper, List.of(Players.class)).errorHandler(reported)
                .flushInterval(Duration.ofMinutes(1)).build()) {
            Players users = other.repository(Players.class);
            for (int i = 1; i <= 3; i++) users.insert(new Player(i, "p" + i));
            assertThrows(DataException.class, other::flush);
            assertEquals(List.of(1L, 3L), stored.rows(Player.class).stream().map(row -> row.get("id")).toList());
            assertEquals(1, reported.all().size());
            assertEquals(2L, ((Player) reported.all().getFirst().value()).id);
        }
    }

    @Test
    void reportsAnUpdateOfARowNoLongerStored() {
        database.put(Player.class, new Player(1, "ann"));
        database.put(Player.class, new Player(2, "bob"));
        Player gone = players.get(1L), stored = players.get(2L);
        database.remove(Player.class, 1L);   // another process deletes the row
        gone.level = 3;
        players.update(gone);
        stored.level = 3;
        players.update(stored);
        assertThrows(DataException.class, data::flush);
        assertEquals(3, database.rows(Player.class).getFirst().get("level"), "the other row of the batch is written");
        assertEquals(1, reported.all().size());
        assertSame(gone, reported.all().getFirst().value());
        assertEquals(DataOperation.UPDATE, reported.all().getFirst().operation());
    }

    @Test
    void reportsEveryRejectedRowEvenWhenNoneSucceeded() {
        players.insert(new Player(1, "ann"));
        players.insert(new Player(2, "bob"));
        database.readOnly = true;
        assertThrows(DataException.class, data::flush);
        assertEquals(3, database.writes.get());
        assertEquals(2, reported.all().size());
        assertEquals(0, data.stats().entities().getFirst().waiting());
        database.readOnly = false;
        data.flush();
        assertEquals(List.of(), names());
    }

    @Test
    void reportsASingleRejectedRowWithoutWaitingForAnotherBatch() {
        database.put(Player.class, new Player(1, "ann"));
        database.badRows = entity -> ((Player) entity).name.length() > 8;
        Player longName = players.get(1L);
        longName.name = "a name longer than eight";
        players.update(longName);
        assertThrows(DataException.class, data::flush);
        assertEquals(1, database.writes.get());
        assertEquals(1, reported.all().size());
        assertSame(longName, reported.all().getFirst().value());
        assertEquals(0, data.stats().entities().getFirst().waiting());
        assertEquals(List.of("ann"), names());
    }

    @Test
    void writesAChangeMadeWhileItsRowIsWrittenInTheNextRound() throws Exception {
        Player player = new Player(1, "ann");
        players.insert(player);
        database.writeGate = new CountDownLatch(1);
        try (ExecutorService thread = Executors.newSingleThreadExecutor()) {
            Future<?> round = thread.submit(data::flush);
            while (database.writes.get() == 0) Thread.onSpinWait();   // the round has read the player and waits to store it
            player.level = 2;
            players.update(player);
            database.writeGate.countDown();
            round.get();
        }
        assertEquals(1, database.rows(Player.class).getFirst().get("level"), "as the round read it");
        assertEquals(1, data.stats().entities().getFirst().waiting(), "the change made meanwhile");
        data.flush();
        assertEquals(2, database.rows(Player.class).getFirst().get("level"));
        assertEquals(List.of(), reported.all());
    }

    @Test
    void deletesARowDeletedWhileItsInsertIsWritten() throws Exception {
        players.insert(new Player(1, "ann"));
        database.writeGate = new CountDownLatch(1);
        try (ExecutorService thread = Executors.newSingleThreadExecutor()) {
            Future<?> round = thread.submit(data::flush);
            while (database.writes.get() == 0) Thread.onSpinWait();
            players.delete(1L);   // not dropped with the insert: that insert is on its way to the database
            database.writeGate.countDown();
            round.get();
        }
        assertEquals(List.of("ann"), names());
        data.flush();
        assertEquals(List.of(), names());
        assertEquals(List.of(), reported.all());
    }

    @Test
    void anUncertainResultInAJdbcChainOverridesATransientError() {
        var unknown = new UnknownWriteResultException(new ConnectException());
        var connection = new SQLTransientConnectionException();
        connection.setNextException(new SQLException(unknown));
        var mapper = new DelegatingEntityMapper(new MemoryMapper()) {
            @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch) throws Exception {
                throw connection;
            }
            @Override public boolean isRetryable(Throwable failure) { return true; }
        };
        try (var other = GameData.builder().repositories(mapper, List.of(Players.class)).errorHandler(reported)
                .flushInterval(Duration.ofHours(1)).build()) {
            other.repository(Players.class).insert(new Player(1, "ann"));
            other.repository(Players.class).insert(new Player(2, "bob"));
            assertThrows(DataException.class, other::flush);
            assertEquals(1, other.stats().entities().getFirst().failures());
            assertEquals(2, reported.all().size());
            assertSame(unknown, reported.all().getFirst().cause());
        }
    }

    @Test
    void shutdownStopsAnActiveEntityRoundBeforeTheNextBatch() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stored = new MemoryMapper() {
            @Override public void write(EntityType type, DataOperation operation, List<? extends Change> batch)
                    throws ConnectException, InterruptedException {
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
                super.write(type, operation, batch);
            }
        };
        var other = GameData.builder().repositories(stored, List.of(Players.class)).errorHandler(reported)
                .batchSize(1).flushInterval(Duration.ofMinutes(1)).shutdownTimeout(Duration.ZERO).build();
        var users = other.repository(Players.class);
        users.insert(new Player(1, "ann"));
        users.insert(new Player(2, "bob"));
        var writing = new FutureTask<Void>(other::flush, null);
        var closing = new FutureTask<>(() -> assertThrows(DataException.class, other::close));
        Thread.ofPlatform().start(writing);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Thread.ofPlatform().start(closing);
            Fixtures.awaitClose(other::flushLogs);
        } finally {
            release.countDown();
            other.close();
        }
        writing.get(5, TimeUnit.SECONDS);
        closing.get(5, TimeUnit.SECONDS);
        assertEquals(1, stored.writes.get());
        assertEquals(1, reported.all().size());
        assertEquals(0, other.stats().entities().getFirst().waiting());
    }

    @Test
    void closeCountsAnEntityRejectedByAnEarlierRoundWhileClosing() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var stored = new MemoryMapper();
        stored.badRows = row -> {
            entered.countDown();
            try {
                return release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
        };
        var other = GameData.builder().repositories(stored, List.of(Players.class)).errorHandler(reported)
                .flushInterval(Duration.ofMinutes(1)).build();
        other.repository(Players.class).insert(new Player(1, "ann"));
        var writing = new FutureTask<>(() -> assertThrows(DataException.class, other::flush));
        var closing = new FutureTask<>(() -> assertThrows(DataException.class, other::close));
        Thread.ofPlatform().start(writing);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Thread.ofPlatform().start(closing);
            Fixtures.awaitClose(other::flushLogs);
        } finally {
            release.countDown();
            other.close();
        }
        writing.get(5, TimeUnit.SECONDS);
        assertEquals(DATA_SAVE_FAILED, closing.get(5, TimeUnit.SECONDS).errorCode());
        assertEquals(1, reported.all().size());
    }

    @Test
    void closeRetriesOnceAndReportsTheLastError() {
        GameData other = GameData.builder().repositories(database, List.of(Players.class)).errorHandler(reported)
                .flushInterval(Duration.ofHours(1)).build();
        other.repository(Players.class).insert(new Player(1, "ann"));
        database.unreachable = true;
        assertThrows(DataException.class, other::close);
        assertEquals(2, database.writes.get());
        assertEquals(1, reported.all().size());
        assertInstanceOf(java.net.ConnectException.class, reported.all().getFirst().cause());
    }

    @Test
    void closeHandsOverWhatItCouldNotWrite() {
        Player player = new Player(1, "ann");
        players.insert(player);
        database.unreachable = true;
        DataException failure = assertThrows(DataException.class, data::close);
        assertEquals(DATA_SAVE_FAILED, failure.errorCode());
        assertEquals(1, reported.all().size());
        assertSame(player, reported.all().getFirst().value());
        assertInstanceOf(IllegalStateException.class, reported.all().getFirst().cause());
    }

    @Test
    void refusesAChangeThatCannotFollowTheWaitingOne() {
        MemoryMapper stored = new MemoryMapper();
        try (GameData expiring = GameData.builder().repositories(stored, List.of(Players.class)).errorHandler(reported)
                .flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofNanos(1)).build()) {
            Players accounts = expiring.repository(Players.class);
            stored.put(Player.class, new Player(1, "ann"));
            Player player = accounts.get(1L);
            accounts.delete(1L);
            // The cached absence expires, but the pending delete still rules out an update.
            assertThrows(IllegalStateException.class, () -> accounts.update(player));
        }
    }
}
