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
import cn.managame.data.spi.LogWriter;
import cn.managame.data.spi.UnknownWriteResultException;
import java.util.ArrayList;
import java.util.EnumMap;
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
 * the same round, then replacements, inserts and updates, in batches. The replacements of one group's rows are never
 * split, between batches or within one written in parts: rows that trade map keys only go through together, their
 * deletes before their inserts. Rounds never overlap.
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

    /** Shared by the threads writing one round. Only shutdown sets a deadline. */
    public static final class Round {
        private final boolean hasDeadline;
        private final long deadline;
        private final AtomicInteger written = new AtomicInteger(), dropped = new AtomicInteger();

        private Round(boolean hasDeadline, long deadline) {
            this.hasDeadline = hasDeadline;
            this.deadline = deadline;
        }

        public int dropped() { return dropped.get(); }

        private boolean expired() { return hasDeadline && System.nanoTime() - deadline >= 0; }
    }

    private interface Write { void run() throws Exception; }

    private record Failure(Throwable cause, boolean split) {}

    /** A second transient failure exhausts the retry. Only a definite rejection can be split. */
    private static Failure attempt(Round round, AtomicLong failures, Predicate<Throwable> retryable, Write write) {
        for (int attempt = 0; ; attempt++) {
            try {
                write.run();
                return null;
            } catch (Throwable cause) {
                failures.incrementAndGet();
                if (cause instanceof UnknownWriteResultException) return new Failure(cause, false);
                try {
                    if (!retryable.test(cause)) return new Failure(cause, true);
                } catch (Throwable e) {
                    LOG.log(System.Logger.Level.ERROR, "Cannot classify write failure", e);
                    return new Failure(cause, false);
                }
                if (attempt != 0 || round.expired()) return new Failure(cause, false);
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

    /** Writes everything waiting, and returns when done. */
    public Round writeAll() { return writeAll(false, 0); }

    /** Writes everything waiting, starting no write after {@code deadline}, a {@link System#nanoTime()}. */
    public Round writeAllBefore(long deadline) { return writeAll(true, deadline); }

    /** Makes every change set and log queue refuse changes from now on. */
    public void refuseChanges() {
        changeSets.forEach(ChangeSet::close);
        logQueues.forEach(LogQueue::close);
    }

    /** Hands everything still waiting to the DataErrorHandler, as not written for {@code cause}; returns how many. */
    public int dropAll(Throwable cause) {
        synchronized (roundLock) {
            int dropped = 0;
            for (ChangeSet changes : changeSets) {
                List<PendingChange> waiting = changes.takeAll();
                changes.dropped.addAndGet(waiting.size());
                for (PendingChange change : waiting) {
                    change.finished = true;
                    reportFailure(null, DATA_SAVE_FAILED, changes.type.entityClass(), change.operation, change.entityOrId(), cause);
                }
                changes.endRound();
                dropped += waiting.size();
            }
            for (LogQueue logs : logQueues) {
                for (Object log; (log = logs.poll()) != null; dropped++) {
                    logs.dropped.incrementAndGet();
                    reportFailure(null, DATA_LOG_SAVE_FAILED, logs.type, LOG_INSERT, log, cause);
                }
            }
            return dropped;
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

    private Round writeAll(boolean hasDeadline, long deadline) {
        synchronized (roundLock) {
            long start = measure || LOG.isLoggable(System.Logger.Level.DEBUG) ? System.nanoTime() : 0;
            Round round = new Round(hasDeadline, deadline);
            List<Runnable> writes = new ArrayList<>();
            for (ChangeSet changes : changeSets) if (!changes.isEmpty()) writes.add(() -> writeChanges(changes, round));
            for (LogQueue logs : logQueues) if (!logs.isEmpty()) writes.add(() -> writeLogs(logs, round));
            if (writePool == null || writes.size() < 2) {
                for (Runnable write : writes) run(write, round);
                return report(round, start);
            }
            List<Future<?>> futures = new ArrayList<>(writes.size());
            for (Runnable write : writes) futures.add(writePool.submit(() -> run(write, round)));
            // Waits for every write even when interrupted: a round that returned early would let the next one write
            // a type this one is still writing.
            boolean interrupted = false;
            for (Future<?> future : futures) {
                while (!future.isDone()) {
                    try {
                        future.get();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    } catch (ExecutionException e) {
                        // run() has logged it
                    }
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
            return report(round, start);
        }
    }

    /** Logs at DEBUG what a round that had something to do did. */
    private Round report(Round round, long start) {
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
        return round;
    }

    private static void run(Runnable write, Round round) {
        try {
            write.run();
        } catch (Throwable e) {
            round.dropped.incrementAndGet();
            LOG.log(System.Logger.Level.ERROR, "writing data failed", e);
        }
    }

    private void writeChanges(ChangeSet changes, Round round) {
        List<PendingChange> taken = changes.takeAll();
        try {
            if (taken.isEmpty()) return;
            Map<DataOperation, List<PendingChange>> byOperation = byOperation(taken);
            for (DataOperation operation : WRITE_ORDER) {
                List<PendingChange> rows = byOperation.getOrDefault(operation, List.of());
                for (int from = 0, to; from < rows.size(); from = to) {
                    if (round.expired()) return;
                    to = endOfPart(rows, Math.min(rows.size(), from + batchSize), operation);
                    writeEntities(round, changes, operation, rows.subList(from, to));
                }
            }
        } finally {
            changes.endRound();
        }
    }

    private void writeEntities(Round round, ChangeSet changes, DataOperation operation, List<PendingChange> batch) {
        Failure failure = attempt(round, changes.failures, changes.mapper::isRetryable,
                () -> changes.mapper.write(changes.type, operation, batch));
        if (failure == null) {
            changes.written.addAndGet(batch.size());
            round.written.addAndGet(batch.size());
            for (PendingChange row : batch) row.finished = true;
        } else if (failure.split && endOfPart(batch, 1, operation) < batch.size()) {
            for (int from = 0, to; from < batch.size(); from = to) {
                if (round.expired()) return;
                to = endOfPart(batch, from + 1, operation);
                writeEntities(round, changes, operation, batch.subList(from, to));
            }
        } else {
            changes.dropped.addAndGet(batch.size());
            for (PendingChange row : batch) {
                row.finished = true;
                row.rejected = !(failure.cause instanceof UnknownWriteResultException);
                reportFailure(round, DATA_SAVE_FAILED, changes.type.entityClass(), operation, row.entityOrId(), failure.cause);
            }
        }
    }

    private static int endOfPart(List<PendingChange> rows, int end, DataOperation operation) {
        if (operation == DELETE_INSERT) {
            var group = rows.get(end - 1).group;
            if (group != null) while (end < rows.size() && group.equals(rows.get(end).group)) end++;
        }
        return end;
    }

    /** A round of updates alone already has the list it needs, even for a long backlog. */
    private static Map<DataOperation, List<PendingChange>> byOperation(List<PendingChange> taken) {
        DataOperation first = taken.getFirst().operation;
        for (PendingChange change : taken) {
            if (change.operation == first) continue;
            Map<DataOperation, List<PendingChange>> groups = new EnumMap<>(DataOperation.class);
            for (PendingChange row : taken) groups.computeIfAbsent(row.operation, key -> new ArrayList<>()).add(row);
            return groups;
        }
        return Map.of(first, taken);
    }

    /** Hold the queue capacity until each batch, including any retry, is finished. */
    private void writeLogs(LogQueue logs, Round round) {
        int remaining = logs.size();
        var queued = logs.iterator();
        while (remaining > 0 && queued.hasNext() && !round.expired()) {
            int count = Math.min(batchSize, remaining);
            List<Object> batch = new ArrayList<>(count);
            while (batch.size() < count && queued.hasNext()) batch.add(queued.next());
            int finished = writeLogs(round, logs, batch);
            logs.removeFirst(finished);
            remaining -= finished;
        }
    }

    /** On a shutdown timeout, leave the unattempted suffix for dropAll. */
    private int writeLogs(Round round, LogQueue logs, List<Object> batch) {
        Failure failure = attempt(round, logs.failures, logs.writer::isRetryable, () -> logs.writer.write(logs.type, batch));
        if (failure == null) {
            logs.written.addAndGet(batch.size());
            round.written.addAndGet(batch.size());
        } else if (failure.split && batch.size() > 1) {
            int finished = 0;
            for (Object log : batch) {
                if (round.expired()) break;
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
