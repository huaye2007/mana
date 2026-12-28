package cn.managame.data;

import static cn.managame.FrameworkErrorCodes.DATA_LOG_SAVE_FAILED;
import static cn.managame.FrameworkErrorCodes.DATA_SAVE_FAILED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.managame.data.Fixtures.ItemLog;
import cn.managame.data.Fixtures.ItemLogs;
import cn.managame.data.Fixtures.Player;
import cn.managame.data.Fixtures.Players;
import cn.managame.data.Fixtures.ReportedFailures;
import cn.managame.data.spi.LogWriter;
import cn.managame.data.spi.RetryableFailures;
import cn.managame.data.spi.UnknownWriteResultException;
import java.net.SocketTimeoutException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;

/** Logs go wherever the application's LogWriter sends them, such as a log service over HTTP. */
class LogRepositoryTest {
    private final ReportedFailures reported = new ReportedFailures();

    /** A log service the application reports to; it answers 503 while busy. */
    static final class LogService implements LogWriter {
        final List<Object> received = new ArrayList<>();
        volatile boolean busy;

        /** What the application's HTTP client throws for a 503. */
        static final class Unavailable extends Exception {}

        @Override public synchronized void write(Class<?> logType, List<Object> logs) throws Unavailable {
            if (busy) throw new Unavailable();
            received.addAll(logs);
        }

        @Override public boolean isRetryable(Throwable failure) { return failure instanceof Unavailable || LogWriter.super.isRetryable(failure); }
    }

    private GameData start(LogWriter writer, int capacity) {
        return GameData.builder().logRepositories(writer, List.of(ItemLogs.class)).errorHandler(reported)
                .logQueueCapacity(capacity).flushInterval(Duration.ofMinutes(1)).cacheExpire(Duration.ofMinutes(2)).build();
    }

    record Login(long id) {}
    static final class Logins extends LogRepository<Login> {}

    @Test
    void aRejectedLogDoesNotStopTheNextQueueInTheRound() {
        var saved = new ArrayList<>();
        LogWriter writer = (type, logs) -> {
            if (type == ItemLog.class) throw new IllegalArgumentException("bad item log");
            saved.addAll(logs);
        };
        try (var data = GameData.builder().logRepositories(writer, List.of(ItemLogs.class, Logins.class))
                .flushInterval(Duration.ofHours(1)).errorHandler(reported).build()) {
            data.repository(ItemLogs.class).insert(new ItemLog(1, 2, 3));
            data.repository(Logins.class).insert(new Login(1));
            assertThrows(DataException.class, data::flushLogs);
            data.flushLogs();
            assertEquals(List.of(new Login(1)), saved);
            assertEquals(1, reported.all().size());
        }
    }

    @Test
    void wrappedUnknownResultsOverrideRetryAndSplit() {
        List<Object> written = new ArrayList<>();
        var unknown = new UnknownWriteResultException(new SocketTimeoutException());
        var transientFailure = new SocketTimeoutException();
        var wrapper = new IllegalStateException(transientFailure);
        transientFailure.addSuppressed(wrapper);
        assertTrue(RetryableFailures.isRetryable(transientFailure));
        wrapper.addSuppressed(unknown);
        assertFalse(RetryableFailures.isRetryable(transientFailure));
        try (GameData data = start((type, logs) -> {
            written.addAll(logs);
            throw new IllegalStateException(unknown);
        }, 2)) {
            var logs = data.repository(ItemLogs.class);
            logs.insert(new ItemLog(1, 1, 1));
            logs.insert(new ItemLog(1, 1, 2));
            assertThrows(DataException.class, data::flushLogs);
            assertEquals(2, written.size());
            assertEquals(2, reported.all().size());
            assertEquals(unknown, reported.all().getFirst().cause());
        }
    }

    @Test
    void interruptingCloseStillWaitsForLogsAndRestoresTheInterrupt() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        GameData data = start((type, batch) -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("test timeout");
        }, 1);
        data.repository(ItemLogs.class).insert(new ItemLog(1, 1, 1));
        var close = new FutureTask<>(() -> {
            data.close();
            return Thread.currentThread().isInterrupted();
        });
        Thread caller = Thread.ofPlatform().start(close);
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            caller.interrupt();
            assertThrows(TimeoutException.class, () -> close.get(50, TimeUnit.MILLISECONDS));
        } finally {
            release.countDown();
        }
        assertTrue(close.get(5, TimeUnit.SECONDS));
        assertEquals(1, data.stats().logs().getFirst().written());
    }

    @Test
    void shutdownStopsAnActiveRoundBeforeTheNextBatch() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var written = new ArrayList<>();
        GameData data = GameData.builder().logRepositories((type, batch) -> {
            written.addAll(batch);
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
        }, List.of(ItemLogs.class)).batchSize(1).errorHandler(reported)
                .flushInterval(Duration.ofMillis(100)).shutdownTimeout(Duration.ZERO).build();
        var logs = data.repository(ItemLogs.class);
        ItemLog first = new ItemLog(1, 1, 1), second = new ItemLog(1, 1, 2);
        logs.insert(first);
        logs.insert(second);
        var closing = new FutureTask<>(() -> assertThrows(DataException.class, data::close));
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Thread.ofPlatform().start(closing);
            Fixtures.awaitClose(data::flush);
        } finally {
            release.countDown();
            data.close();
        }
        closing.get(5, TimeUnit.SECONDS);
        assertEquals(List.of(first), written);
        assertEquals(List.of(second), reported.all().stream().map(DataFailure::value).toList());
    }

    @Test
    void writesLogsInBatchesInOrder() {
        LogService service = new LogService();
        try (GameData data = start(service, 100)) {
            ItemLogs logs = data.repository(ItemLogs.class);
            for (int i = 0; i < 3; i++) assertTrue(logs.insert(new ItemLog(100, 5001, i)));
            data.flushLogs();
        }
        assertEquals(List.of(new ItemLog(100, 5001, 0), new ItemLog(100, 5001, 1), new ItemLog(100, 5001, 2)), service.received);
    }

    @Test
    void reportsRetryableLogsOnceAfterTwoAttempts() {
        LogService service = new LogService();
        try (GameData data = start(service, 100)) {
            data.repository(ItemLogs.class).insert(new ItemLog(100, 5001, 1));
            service.busy = true;
            assertThrows(DataException.class, data::flushLogs);
            assertEquals(2, data.stats().logs().getFirst().failures());
            assertEquals(0, data.stats().logs().getFirst().queued());
            service.busy = false;
            data.flushLogs();
        }
        assertEquals(List.of(), service.received);
        assertEquals(1, reported.all().size());
    }

    @Test
    void dropsALogTheWriterRefusesAndWritesTheOthers() {
        List<Object> written = new ArrayList<>();
        LogWriter refusesNegative = (logType, logs) -> {
            for (Object log : logs) if (((ItemLog) log).delta() < 0) throw new IllegalArgumentException("negative delta");
            written.addAll(logs);
        };
        try (GameData data = start(refusesNegative, 100)) {
            ItemLogs logs = data.repository(ItemLogs.class);
            logs.insert(new ItemLog(100, 5001, 1));
            logs.insert(new ItemLog(100, 5001, -1));
            logs.insert(new ItemLog(100, 5001, 2));
            assertThrows(DataException.class, data::flushLogs);
        }
        assertEquals(List.of(new ItemLog(100, 5001, 1), new ItemLog(100, 5001, 2)), written);
        assertEquals(1, reported.all().size());
        assertEquals(new ItemLog(100, 5001, -1), reported.all().getFirst().value());
    }

    @Test
    void refusesLogsBeyondTheQueuesCapacity() {
        LogService service = new LogService();
        try (GameData data = start(service, 2)) {
            ItemLogs logs = data.repository(ItemLogs.class);
            assertTrue(logs.insert(new ItemLog(100, 5001, 1)));
            assertTrue(logs.insert(new ItemLog(100, 5001, 2)));
            ItemLog third = new ItemLog(100, 5001, 3);
            assertFalse(logs.insert(third));
            assertEquals(DATA_LOG_SAVE_FAILED, reported.all().getFirst().errorCode());
            assertEquals(third, reported.all().getFirst().value());
        }
        assertEquals(2, service.received.size());
    }

    @Test
    void aLogDestinationThatHangsOrFailsNeverHoldsUpEntities() throws Exception {
        MemoryMapper database = new MemoryMapper();
        CountDownLatch writing = new CountDownLatch(1), release = new CountDownLatch(1);
        LogWriter hanging = (logType, logs) -> {
            writing.countDown();
            release.await();
            throw new SocketTimeoutException();
        };
        GameData data = GameData.builder().repositories(database, List.of(Players.class)).logRepositories(hanging, List.of(ItemLogs.class))
                .errorHandler(reported).flushInterval(Duration.ofMillis(20)).shutdownTimeout(Duration.ZERO).build();
        var closing = new FutureTask<>(() -> assertThrows(DataException.class, data::close));
        try {
            data.repository(ItemLogs.class).insert(new ItemLog(100, 5001, 1));
            assertTrue(writing.await(5, TimeUnit.SECONDS), "a log round waits in the writer");
            data.repository(Players.class).insert(new Player(1, "ann"));
            data.flush();
            assertEquals(1, database.rows(Player.class).size(), "written while the logs' round waits");
            Thread.ofPlatform().start(closing);
            Fixtures.awaitClose(data::flush);
        } finally {
            release.countDown();
            data.close();
        }
        assertEquals(DATA_SAVE_FAILED, closing.get(5, TimeUnit.SECONDS).errorCode());
        assertEquals(1, data.stats().logs().getFirst().failures(), "no retry after the deadline");
        assertEquals(DATA_LOG_SAVE_FAILED, reported.all().getFirst().errorCode());
    }

    @Test
    void reportsEveryLogOfARejectedBatchAndReleasesItsCapacity() {
        LogService service = new LogService();
        boolean[] refusing = {true};
        LogWriter refusesAll = (logType, logs) -> {
            if (refusing[0]) throw new IllegalStateException("the service answers, but takes no logs");
            service.write(logType, logs);
        };
        try (GameData data = start(refusesAll, 2)) {
            ItemLogs logs = data.repository(ItemLogs.class);
            logs.insert(new ItemLog(100, 5001, 1));
            logs.insert(new ItemLog(100, 5001, 2));
            assertThrows(DataException.class, data::flushLogs);
            assertEquals(2, reported.all().size());
            assertEquals(3, data.stats().logs().getFirst().failures());
            refusing[0] = false;
            assertTrue(logs.insert(new ItemLog(100, 5001, 3)));
            data.flushLogs();
        }
        assertEquals(List.of(new ItemLog(100, 5001, 3)), service.received);
    }

    @Test
    void refusesLogsAfterClose() {
        GameData data = start(new LogService(), 10);
        data.close();
        assertThrows(IllegalStateException.class, () -> data.repository(ItemLogs.class).insert(new ItemLog(1, 1, 1)));
    }

    @Test
    void aFailedBatchKeepsItsPlaceAndItsCapacity() throws Exception {
        CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
        List<Object> written = new ArrayList<>();
        LogWriter writer = (type, batch) -> {
            if (entered.getCount() > 0) {
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
                throw new SocketTimeoutException();
            }
            written.addAll(batch);
        };
        try (GameData data = GameData.builder().logRepositories(writer, List.of(ItemLogs.class)).errorHandler(reported)
                .batchSize(2).logQueueCapacity(4).flushInterval(Duration.ofMinutes(1)).build()) {
            ItemLogs logs = data.repository(ItemLogs.class);
            ItemLog a = new ItemLog(1, 1, 1), b = new ItemLog(1, 1, 2), c = new ItemLog(1, 1, 3), d = new ItemLog(1, 1, 4);
            logs.insert(a);
            logs.insert(b);
            logs.insert(c);
            var flush = new FutureTask<Void>(data::flushLogs, null);
            Thread.ofPlatform().start(flush);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(logs.insert(d));
                assertFalse(logs.insert(d));
            } finally {
                release.countDown();
            }
            flush.get(5, TimeUnit.SECONDS);
            assertEquals(List.of(a, b, c), written);
            assertEquals(1, data.stats().logs().getFirst().queued());
            data.flushLogs();
            assertEquals(List.of(a, b, c, d), written);
        }
    }

    @Test
    void aBrokenRetryDecisionReportsTheBatchWithoutReplayingIt() {
        List<Object> written = new ArrayList<>();
        LogWriter writer = new LogWriter() {
            boolean first = true;
            @Override public void write(Class<?> type, List<Object> logs) {
                if (first) {
                    first = false;
                    throw new IllegalStateException();
                }
                written.addAll(logs);
            }
            @Override public boolean isRetryable(Throwable failure) { throw new IllegalStateException(); }
        };
        try (GameData data = start(writer, 2)) {
            ItemLogs logs = data.repository(ItemLogs.class);
            logs.insert(new ItemLog(1, 1, 1));
            logs.insert(new ItemLog(1, 1, 2));
            assertThrows(DataException.class, data::flushLogs);
            assertEquals(0, data.stats().logs().getFirst().queued());
            data.flushLogs();
            assertEquals(0, written.size());
            assertEquals(2, reported.all().size());
        }
    }

    @Test
    void closeReportsRowsGivenUpDuringItsOwnRound() {
        GameData data = start((type, logs) -> {
            if (logs.contains(new ItemLog(1, 1, -1))) throw new IllegalArgumentException();
        }, 2);
        ItemLogs logs = data.repository(ItemLogs.class);
        logs.insert(new ItemLog(1, 1, -1));
        logs.insert(new ItemLog(1, 1, 2));
        assertThrows(DataException.class, data::close);
        assertEquals(1, reported.all().size());
        assertEquals(1, data.stats().logs().getFirst().written());
    }

    @Test
    void aTimeoutDuringTheSplitRetriesOnlyThatLogAndPreservesOrder() {
        ItemLog first = new ItemLog(1, 1, 1), second = new ItemLog(1, 1, 2), third = new ItemLog(1, 1, 3);
        List<Object> written = new ArrayList<>();
        LogWriter writer = new LogWriter() {
            boolean recovering;
            @Override public void write(Class<?> type, List<Object> batch) throws Exception {
                if (!recovering && batch.size() > 1) throw new IllegalArgumentException();
                if (!recovering && batch.getFirst() == second) {
                    recovering = true;
                    throw new SocketTimeoutException();
                }
                written.addAll(batch);
            }
        };
        try (GameData data = start(writer, 3)) {
            ItemLogs logs = data.repository(ItemLogs.class);
            logs.insert(first);
            logs.insert(second);
            logs.insert(third);
            data.flushLogs();
            assertEquals(2, data.stats().logs().getFirst().failures());
            assertEquals(0, data.stats().logs().getFirst().queued());
            assertEquals(List.of(first, second, third), written);
            assertEquals(List.of(), reported.all());
        }
    }
}
