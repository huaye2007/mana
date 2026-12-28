package cn.managame.data.internal;

import static cn.managame.FrameworkErrorCodes.DATA_LOG_SAVE_FAILED;
import static cn.managame.FrameworkErrorCodes.DATA_SAVE_FAILED;
import static cn.managame.data.DataOperation.DELETE;
import static cn.managame.data.DataOperation.DELETE_INSERT;
import static cn.managame.data.DataOperation.INSERT;
import static cn.managame.data.DataOperation.LOG_INSERT;
import static cn.managame.data.DataOperation.UPDATE;

import cn.managame.data.DataErrorHandler;
import cn.managame.data.DataFailure;
import cn.managame.data.DataOperation;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.InsertFailureException;
import cn.managame.data.spi.LogWriter;
import cn.managame.data.spi.UnknownWriteResultException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Writes every entity type's changes through its {@link EntityMapper} and every log type's logs through its
 * {@link LogWriter}, in rounds. In a round each change set and log queue with something waiting is written by one of
 * the write threads, so different types are written at once while one type is written by one thread at a time, in the
 * order its changes were made. A type's deletes are written first, so a row can take the unique value of one deleted in
 * the same round, then replacements, inserts and updates, in batches. Rounds never overlap.
 *
 * <p>Retry transient failures once immediately. Split rejected batches into independent parts. Uncertain
 * writes that cannot be replayed and final failures go directly to the DataErrorHandler.
 *
 * <p>GameData keeps two, one for the entities' change sets and one for the logs' queues, so that the rounds of each
 * never wait for the other's.
 *
 * <p>Not API: it may change in any release.
 */
public final class ChangeWriter {
    private static final System.Logger LOG = System.getLogger("cn.managame.data");
    private static final List<DataOperation> WRITE_ORDER = List.of(DELETE, DELETE_INSERT, INSERT, UPDATE);
    private final List<ChangeSet> changeSets;
    private final List<LogQueue> logQueues;
    private final int batchSize;
    private final DataErrorHandler errorHandler;
    private final boolean measure;
    private volatile long rounds, roundNanos;
    /** Writes the types of a round; null with one write thread, when the thread running the round writes them. */
    private final ExecutorService writePool;
    /** Held while a round runs, so rounds never overlap. */
    private final Object roundLock = new Object();
    /** Published before close waits for a running round. */
    private volatile Long deadline;

    /** Shared by the threads writing one round. */
    public static final class Round {
        private final AtomicInteger written = new AtomicInteger(), dropped = new AtomicInteger();

        public int dropped() { return dropped.get(); }

        void failed(Throwable cause) {
            dropped.incrementAndGet();
            LOG.log(System.Logger.Level.ERROR, "writing data failed", cause);
        }
    }

    private boolean expired() {
        Long limit = deadline;
        return limit != null && System.nanoTime() - limit >= 0;
    }

    private interface Write { void run() throws Exception; }

    private record Failure(Throwable cause, boolean split) {}

    /** A second transient failure exhausts the retry. Only a definite rejection can be split. */
    private Failure attempt(AtomicLong failures, Predicate<Throwable> retryable, Write write) {
        for (int attempt = 0; ; attempt++) {
            try {
                write.run();
                return null;
            } catch (Throwable cause) {
                failures.incrementAndGet();
                try {
                    Throwable unknown = WriteFailures.find(cause, ignored -> false);
                    if (unknown != null) return new Failure(unknown, false);
                    if (cause instanceof InsertFailureException insert) {
                        if (insert.inserted() > 0 || !retryable.test(insert.getCause())) return new Failure(insert, true);
                        write = insert::retry;
                    } else if (!retryable.test(cause)) return new Failure(cause, true);
                } catch (Throwable e) {
                    LOG.log(System.Logger.Level.ERROR, "Cannot classify write failure", e);
                    return new Failure(cause, false);
                }
                if (attempt != 0 || expired()) return new Failure(cause, false);
                LOG.log(System.Logger.Level.WARNING, () -> "Retrying failed write once: " + cause);
            }
        }
    }

    public ChangeWriter(List<ChangeSet> changeSets, List<LogQueue> logQueues, int batchSize, int writeThreads, DataErrorHandler errorHandler, boolean measure) {
        this.changeSets = List.copyOf(changeSets);
        this.logQueues = List.copyOf(logQueues);
        this.batchSize = batchSize;
        this.errorHandler = errorHandler;
        this.measure = measure;
        writePool = writeThreads > 1
                ? Executors.newFixedThreadPool(writeThreads, Thread.ofPlatform().name("game-data-write-", 0).factory()) : null;
    }

    public long rounds() { return rounds; }

    public long roundNanos() { return roundNanos; }

    /** Stops new changes and applies the same deadline to current and subsequent rounds. */
    public void refuseChanges(long deadline) {
        this.deadline = deadline;
        changeSets.forEach(ChangeSet::close);
        logQueues.forEach(LogQueue::close);
    }

    /** Total dropped across all rounds, including the one in progress and any shutdown timeout. */
    public long dropped() {
        long count = 0;
        for (ChangeSet changes : changeSets) count += changes.dropped();
        for (LogQueue logs : logQueues) count += logs.dropped();
        return count;
    }

    /** Hands everything still waiting to the DataErrorHandler, as not written for {@code cause}. */
    public void dropAll(Throwable cause) {
        synchronized (roundLock) {
            for (ChangeSet changes : changeSets) {
                for (var rows : changes.takeAll().values()) {
                    changes.dropped.addAndGet(rows.size());
                    for (PendingChange change : rows) {
                        change.failed(true);
                        reportFailure(null, DATA_SAVE_FAILED, changes.type().entityClass(), change.operation, change.entityOrId(changes.keys), cause);
                    }
                }
                changes.endRound();
            }
            for (LogQueue logs : logQueues) {
                for (Object log; (log = logs.poll()) != null; ) {
                    logs.dropped.incrementAndGet();
                    reportFailure(null, DATA_LOG_SAVE_FAILED, logs.type, LOG_INSERT, log, cause);
                }
            }
        }
    }

    public void shutdown() {
        if (writePool != null) writePool.shutdown();
    }

    /** Hands a change or log given up on to the DataErrorHandler, counted as dropped in {@code round} when there is one. */
    public void reportFailure(Round round, int errorCode, Class<?> type, DataOperation operation, Object value, Throwable cause) {
        if (round != null) round.dropped.incrementAndGet();
        try {
            errorHandler.onError(new DataFailure(errorCode, type, operation, value, cause));
        } catch (Throwable e) {
            LOG.log(System.Logger.Level.ERROR, "DataErrorHandler failed", e);
        }
    }

    /** Writes everything waiting, starting no new batch after the shutdown deadline. */
    public int writeAll() {
        synchronized (roundLock) {
            long start = measure || LOG.isLoggable(System.Logger.Level.DEBUG) ? System.nanoTime() : 0;
            if (expired()) return 0;
            Round round = null;
            for (LogQueue logs : logQueues) {
                if (logs.isEmpty()) continue;
                if (round == null) round = new Round();
                try {
                    writeLogs(logs, round);
                } catch (Throwable e) {
                    round.failed(e);
                }
            }
            List<ChangeSet> writes = null;
            for (ChangeSet changes : changeSets) {
                if (changes.isEmpty()) continue;
                if (writes == null) writes = new ArrayList<>();
                writes.add(changes);
            }
            if (writes == null) return round == null ? 0 : report(round, start);
            Round entities = round == null ? new Round() : round;
            if (writePool == null || writes.size() < 2) {
                for (var changes : writes) run(changes, entities);
                return report(entities, start);
            }
            List<Future<?>> futures = new ArrayList<>(writes.size());
            for (var changes : writes) futures.add(writePool.submit(() -> run(changes, entities)));
            for (Future<?> future : futures) {
                try {
                    await(future);
                } catch (ExecutionException e) {
                    // run() has logged it
                }
            }
            return report(entities, start);
        }
    }

    /** A round and close both wait for started writes, even when the waiting thread is interrupted. */
    public static void await(Future<?> write) throws ExecutionException {
        boolean interrupted = false;
        try {
            for (;;) {
                try {
                    write.get();
                    return;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** Logs at DEBUG what a round that had something to do did. */
    private int report(Round round, long start) {
        int written = round.written.get(), dropped = round.dropped();
        if (dropped > 0)
            LOG.log(System.Logger.Level.ERROR, () -> "Gave up " + dropped + (changeSets.isEmpty() ? " log writes" : " entity writes"));
        if (written + dropped > 0 && start != 0) {
            long elapsed = System.nanoTime() - start;
            if (measure) {
                rounds++;
                roundNanos += elapsed;
            }
            LOG.log(System.Logger.Level.DEBUG, () -> "Wrote " + written + (changeSets.isEmpty() ? " logs" : " changes") + " in "
                    + TimeUnit.NANOSECONDS.toMillis(elapsed) + " ms, " + dropped + " dropped");
        }
        return dropped;
    }

    private void run(ChangeSet changes, Round round) {
        try {
            writeChanges(changes, round);
        } catch (Throwable e) {
            round.failed(e);
        }
    }

    private void writeChanges(ChangeSet changes, Round round) {
        Map<DataOperation, List<PendingChange>> byOperation = changes.takeAll();
        try {
            for (DataOperation operation : WRITE_ORDER) {
                List<PendingChange> rows = byOperation.getOrDefault(operation, List.of());
                for (int from = 0, to; from < rows.size(); from = to) {
                    if (expired()) return;
                    to = from + Math.min(batchSize, rows.size() - from);
                    var batch = rows.subList(from, to);
                    writeEntities(round, changes, operation, batch, () -> changes.mapper.write(changes.type(), operation, batch));
                }
            }
        } finally {
            changes.endRound();
        }
    }

    private void writeEntities(Round round, ChangeSet changes, DataOperation operation, List<PendingChange> batch, Write write) {
        Failure failure = attempt(changes.failures, changes.mapper::isRetryable, write);
        if (failure == null) {
            written(round, changes, batch);
            return;
        }
        var insert = operation == INSERT && failure.cause instanceof InsertFailureException e ? e : null;
        Throwable cause = insert == null ? failure.cause : insert.getCause();
        if (failure.split && batch.size() > 1) {
            int start = insert == null ? 0 : insert.inserted();
            if (start > 0) written(round, changes, batch.subList(0, start));
            for (int i = start; i < batch.size(); i++) {
                if (expired()) return;
                int index = i;
                var single = List.of(batch.get(i));
                writeEntities(round, changes, operation, single, insert == null
                        ? () -> changes.mapper.write(changes.type(), operation, single) : () -> insert.retryOne(index));
            }
        } else {
            changes.dropped.addAndGet(batch.size());
            var check = insert == null ? InsertFailureException.IdCheck.UNCHECKED : insert.idCheck();
            for (PendingChange row : batch) {
                row.failed(!(cause instanceof UnknownWriteResultException));
                switch (check) {
                    case PRESENT, FAILED -> changes.blockWrites(row.id);
                    case ABSENT -> { }
                    case UNCHECKED -> {
                        if (operation == INSERT && failure.split) checkRejectedInsert(changes, row.id, cause);
                    }
                }
                reportFailure(round, DATA_SAVE_FAILED, changes.type().entityClass(), operation, row.entityOrId(changes.keys), cause);
            }
        }
    }

    private static void written(Round round, ChangeSet changes, List<PendingChange> batch) {
        changes.written.addAndGet(batch.size());
        round.written.addAndGet(batch.size());
        for (PendingChange row : batch) row.written();
    }

    /** Only a rejected individual insert needs a lookup. Never let a later change overwrite an unverified row. */
    private static void checkRejectedInsert(ChangeSet changes, Object id, Throwable failure) {
        try {
            if (changes.mapper.load(changes.type(), id) == null) return;
        } catch (Exception unreadable) {
            if (failure != unreadable) failure.addSuppressed(unreadable);
        }
        changes.blockWrites(id);
    }

    /** Hold the queue capacity until each batch, including any retry, is finished. */
    private void writeLogs(LogQueue logs, Round round) {
        int remaining = logs.size();
        var queued = logs.iterator();
        while (remaining > 0 && queued.hasNext() && !expired()) {
            int count = Math.min(batchSize, remaining);
            List<Object> batch = new ArrayList<>(count);
            while (batch.size() < count && queued.hasNext()) batch.add(queued.next());
            if (expired()) break;
            int finished = writeLogs(round, logs, batch);
            logs.removeFirst(finished);
            remaining -= finished;
        }
    }

    /** On a shutdown timeout, leave the unattempted suffix for dropAll. */
    private int writeLogs(Round round, LogQueue logs, List<Object> batch) {
        Failure failure = attempt(logs.failures, logs.writer::isRetryable, () -> logs.writer.write(logs.type, batch));
        if (failure == null) {
            logs.written.addAndGet(batch.size());
            round.written.addAndGet(batch.size());
        } else if (failure.split && batch.size() > 1) {
            int finished = 0;
            for (Object log : batch) {
                if (expired()) break;
                finished += writeLogs(round, logs, List.of(log));
            }
            return finished;
        } else {
            logs.dropped.addAndGet(batch.size());
            for (Object log : batch) reportFailure(round, DATA_LOG_SAVE_FAILED, logs.type, LOG_INSERT, log, failure.cause);
        }
        return batch.size();
    }
}
