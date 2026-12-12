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
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;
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
 * <p>Changes and logs start with a batch. A failure the mapper or writer calls
 * retryable leaves the batch for the next round, and a mapper or writer that failed so twice in a row gets nothing more
 * in the round, which would only wait out the same timeout again. Any other failure may be a row's or the database's,
 * and writing the batch one row at a time tells them apart: when some of its rows are written the database works, so
 * rejected rows go to the DataErrorHandler unless an earlier change may still hold a key they need. When none
 * succeed, all are kept for the next round.
 *
 * <p>GameData keeps two, one for the entities' change sets and one for the logs' queues, so that the rounds of each
 * never wait for the other's.
 *
 * <p>Not API: it may change in any release.
 */
public final class ChangeWriter {
    private static final System.Logger LOG = System.getLogger("cn.managame.data");
    private static final List<DataOperation> WRITE_ORDER = List.of(DELETE, DELETE_INSERT, INSERT, UPDATE);
    private static final int MAX_FAILURES_IN_A_ROW = 2;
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

    /** What one round left: changes kept for a later round, changes dropped, and each target's failures in a row. */
    public static final class Round {
        private final boolean hasDeadline;
        private final long deadline;
        /** By mapper or writer, each standing for the database or service it writes to. */
        private final ConcurrentHashMap<Object, AtomicInteger> failuresInARow = new ConcurrentHashMap<>();
        private final AtomicInteger written = new AtomicInteger(), unwritten = new AtomicInteger(), dropped = new AtomicInteger();

        private Round(boolean hasDeadline, long deadline) {
            this.hasDeadline = hasDeadline;
            this.deadline = deadline;
        }

        /** Changes and logs kept for a later round after failures. */
        public int unwritten() { return unwritten.get(); }

        /** Changes and logs handed to the DataErrorHandler. */
        public int dropped() { return dropped.get(); }

        private boolean shouldStop(Object target) {
            return hasDeadline && System.nanoTime() - deadline >= 0 || failuresOf(target).get() >= MAX_FAILURES_IN_A_ROW;
        }

        private void success(Object target, int count) {
            failuresOf(target).set(0);
            written.addAndGet(count);
        }

        private Failure failure(Object target, Predicate<Throwable> isRetryable, Throwable cause) {
            boolean retry;
            try {
                retry = isRetryable.test(cause);
            } catch (Throwable e) {
                LOG.log(System.Logger.Level.ERROR, "Cannot classify write failure, keeping the batch", e);
                retry = true;
            }
            if (retry) failuresOf(target).incrementAndGet();
            else failuresOf(target).set(0);
            return new Failure(cause, retry);
        }

        private AtomicInteger failuresOf(Object target) {
            return failuresInARow.computeIfAbsent(target, key -> new AtomicInteger());
        }
    }

    private record Failure(Throwable cause, boolean retry) {}
    private record Rejected(PendingChange row, Throwable cause) {}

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

    public boolean isEmpty() {
        for (ChangeSet changes : changeSets) if (!changes.isEmpty()) return false;
        for (LogQueue logs : logQueues) if (!logs.isEmpty()) return false;
        return true;
    }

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
        reportFailure(round, new DataFailure(errorCode, type, operation, value, cause));
    }

    private void reportFailure(Round round, DataFailure failure) {
        if (round != null) round.dropped.incrementAndGet();
        try {
            errorHandler.onError(failure);
        } catch (Throwable e) {
            LOG.log(System.Logger.Level.ERROR, "DataErrorHandler failed", e);
        }
    }

    private Round writeAll(boolean hasDeadline, long deadline) {
        synchronized (roundLock) {
            long start = measure || LOG.isLoggable(System.Logger.Level.DEBUG) ? System.nanoTime() : 0;
            Round round = new Round(hasDeadline, deadline);
            List<IntSupplier> writes = new ArrayList<>();
            for (ChangeSet changes : changeSets) if (!changes.isEmpty()) writes.add(() -> writeChanges(changes, round));
            for (LogQueue logs : logQueues) if (!logs.isEmpty()) writes.add(() -> writeLogs(logs, round));
            if (writePool == null || writes.size() < 2) {
                for (IntSupplier write : writes) run(write, round);
                return report(round, start);
            }
            List<Future<?>> futures = new ArrayList<>(writes.size());
            for (IntSupplier write : writes) futures.add(writePool.submit(() -> run(write, round)));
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
        int written = round.written.get(), unwritten = round.unwritten(), dropped = round.dropped();
        if (written + unwritten + dropped > 0 && start != 0) {
            long elapsed = System.nanoTime() - start;
            if (measure) {
                rounds++;
                roundNanos += elapsed;
            }
            LOG.log(System.Logger.Level.DEBUG, () -> "Wrote " + written + (changeSets.isEmpty() ? " logs" : " changes") + " in "
                    + TimeUnit.NANOSECONDS.toMillis(elapsed) + " ms; " + unwritten + " kept for a later round, " + dropped + " dropped");
        }
        return round;
    }

    private static void run(IntSupplier write, Round round) {
        try {
            round.unwritten.addAndGet(write.getAsInt());
        } catch (Throwable e) {
            round.dropped.incrementAndGet();
            LOG.log(System.Logger.Level.ERROR, "writing data failed", e);
        }
    }

    /** Writes one entity type's changes; returns how many stay for a later round. */
    private int writeChanges(ChangeSet changes, Round round) {
        List<PendingChange> taken = changes.takeAll();
        int remaining = taken.size();
        try {
            if (taken.isEmpty()) return 0;
            boolean keysPending = false;
            Map<DataOperation, List<PendingChange>> byOperation = byOperation(taken);
            for (DataOperation operation : WRITE_ORDER) {
                List<PendingChange> rows = byOperation.getOrDefault(operation, List.of());
                if (keysPending && operation == INSERT && !rows.isEmpty()) {
                    // An upsert after a failed cross-group delete would be erased by the next delete attempt.
                    var pendingDeletes = new HashSet<>();
                    for (var row : byOperation.getOrDefault(DELETE, List.of())) if (!row.finished) pendingDeletes.add(row.id);
                    if (!pendingDeletes.isEmpty()) rows = rows.stream().filter(row -> !pendingDeletes.contains(row.id)).toList();
                }
                for (int from = 0, to; from < rows.size(); from = to) {
                    if (round.shouldStop(changes.mapper)) return remaining;
                    to = endOfPart(rows, Math.min(rows.size(), from + batchSize), operation);
                    List<PendingChange> batch = rows.subList(from, to);
                    Failure failure = writeEntities(round, changes, operation, batch);
                    if (failure == null) {
                        remaining -= batch.size();
                        continue;
                    }
                    boolean freesKeys = operation == DELETE || operation == DELETE_INSERT;
                    if (failure.retry) {
                        if (freesKeys) return remaining;
                        continue;
                    }
                    int finished = splitEntities(round, changes, operation, batch, failure.cause, keysPending);
                    remaining -= finished;
                    // A rejected replacement must not stall unrelated rows. A later conflict may just be
                    // waiting for its key, so keep such failures even if neighbours succeeded.
                    if (freesKeys && finished < batch.size()) keysPending = true;
                }
            }
        } finally {
            changes.endRound();
        }
        return remaining;
    }

    private Failure writeEntities(Round round, ChangeSet changes, DataOperation operation, List<PendingChange> batch) {
        EntityMapper mapper = changes.mapper;
        try {
            mapper.write(changes.type, operation, batch);
        } catch (Throwable cause) {
            changes.failures.incrementAndGet();
            Failure failure = round.failure(mapper, mapper::isRetryable, cause);
            // A lost acknowledgement may hide an applied insert. A rejected insert must remain an insert:
            // replacing it on retry could delete the row that caused a duplicate key error.
            if (operation == INSERT && failure.retry) for (PendingChange change : batch) change.retryInsert = true;
            return failure;
        }
        round.success(mapper, batch.size());
        changes.written.addAndGet(batch.size());
        for (PendingChange change : batch) change.finished = true;
        return null;
    }

    /** Split only after a rejection. Replacements that may trade a unique key are one indivisible part. */
    private int splitEntities(Round round, ChangeSet changes, DataOperation operation, List<PendingChange> batch,
                              Throwable first, boolean keysPending) {
        if (endOfPart(batch, 1, operation) == batch.size()) {
            warnKept(changes.mapper, batch.size(), first);
            return 0;
        }
        List<Rejected> rejected = new ArrayList<>();
        int written = 0;
        for (int from = 0, to; from < batch.size(); from = to) {
            if (round.shouldStop(changes.mapper)) break;
            to = endOfPart(batch, from + 1, operation);
            List<PendingChange> part = batch.subList(from, to);
            Failure failure = writeEntities(round, changes, operation, part);
            if (failure == null) written += part.size();
            else if (!failure.retry) for (PendingChange row : part) rejected.add(new Rejected(row, failure.cause));
        }
        if (written == 0 || keysPending) {
            if (!rejected.isEmpty()) warnKept(changes.mapper, rejected.size(), rejected.getFirst().cause);
            return written;
        }
        for (Rejected rejection : rejected) {
            PendingChange row = rejection.row;
            row.finished = true;
            changes.dropped.incrementAndGet();
            reportFailure(round, DATA_SAVE_FAILED, changes.type.entityClass(), operation, row.entityOrId(), rejection.cause);
        }
        return written + rejected.size();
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

    /** Only remove the finished prefix. Retried logs stay ahead of later arrivals and still occupy capacity. */
    private int writeLogs(LogQueue logs, Round round) {
        int remaining = logs.size();
        var queued = logs.iterator();
        // A producer reserves capacity before linking its log. Only linked entries belong to this round.
        while (remaining > 0 && queued.hasNext()) {
            if (round.shouldStop(logs.writer)) return remaining;
            int count = Math.min(batchSize, remaining);
            List<Object> batch = new ArrayList<>(count);
            while (batch.size() < count && queued.hasNext()) batch.add(queued.next());
            Failure failure = writeLogs(round, logs, batch);
            if (failure != null && failure.retry) return remaining;
            int finished = failure == null ? batch.size() : splitLogs(round, logs, batch, failure.cause);
            logs.removeFirst(finished);
            remaining -= finished;
            if (finished < batch.size()) return remaining;
        }
        return 0;
    }

    private static Failure writeLogs(Round round, LogQueue logs, List<Object> batch) {
        try {
            logs.writer.write(logs.type, batch);
        } catch (Throwable cause) {
            logs.failures.incrementAndGet();
            return round.failure(logs.writer, logs.writer::isRetryable, cause);
        }
        round.success(logs.writer, batch.size());
        logs.written.addAndGet(batch.size());
        return null;
    }

    /** Stop at the first retry. Without a single success keep the entire prefix, including rejected entries. */
    private int splitLogs(Round round, LogQueue logs, List<Object> batch, Throwable first) {
        if (batch.size() == 1) {
            warnKept(logs.writer, 1, first);
            return 0;
        }
        List<DataFailure> rejected = new ArrayList<>();
        int finished = 0;
        for (Object log : batch) {
            if (round.shouldStop(logs.writer)) break;
            Failure failure = writeLogs(round, logs, List.of(log));
            if (failure != null) {
                if (failure.retry) break;
                rejected.add(new DataFailure(DATA_LOG_SAVE_FAILED, logs.type, LOG_INSERT, log, failure.cause));
            }
            finished++;
        }
        if (finished == rejected.size()) {
            if (finished > 0) warnKept(logs.writer, finished, first);
            return 0;
        }
        for (DataFailure rejection : rejected) {
            logs.dropped.incrementAndGet();
            reportFailure(round, rejection);
        }
        return finished;
    }

    private static void warnKept(Object target, int size, Throwable cause) {
        LOG.log(System.Logger.Level.WARNING, () -> "Kept " + size + " failed writes through " + target.getClass().getName()
                + " for the next round. First failure: " + cause);
    }
}
