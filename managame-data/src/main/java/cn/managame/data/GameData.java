package cn.managame.data;

import static cn.managame.FrameworkErrorCodes.DATA_LOAD_FAILED;
import static cn.managame.FrameworkErrorCodes.DATA_LOG_SAVE_FAILED;
import static cn.managame.FrameworkErrorCodes.DATA_SAVE_FAILED;

import cn.managame.data.internal.ChangeSet;
import cn.managame.data.internal.ChangeWriter;
import cn.managame.data.internal.EntityKeys;
import cn.managame.data.internal.LogQueue;
import cn.managame.data.spi.EntityMapper;
import cn.managame.data.spi.EntityType;
import cn.managame.data.spi.LogWriter;
import cn.managame.metrics.Meter;
import cn.managame.metrics.Metrics;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The repositories of a game server and the threads that write what they change. The application picks where each
 * repository's data goes: an {@link EntityMapper} for entities, such as {@code MysqlEntityMapper} or
 * {@code MongoEntityMapper}, and a {@link LogWriter} for logs, such as {@code MysqlLogWriter} or its own:
 *
 * <pre>{@code
 * GameData data = GameData.builder()
 *         .repositories(new MysqlEntityMapper(dataSource, json), List.of(Players.class, Items.class))
 *         .logRepositories((logType, logs) -> logService.post(logType, logs), List.of(ItemLogs.class))
 *         .errorHandler(failures::save)
 *         .build();
 * Players players = data.repository(Players.class);
 * }</pre>
 *
 * <p>Every {@code flushInterval} one thread starts a round that writes the entity changes made since the last one,
 * rows changed several times written once, in batches of {@code batchSize}, each entity type on one of
 * {@code writeThreads} threads. A crash loses changes still waiting in memory. Each repository keeps its entities
 * or groups in a Caffeine cache, which drops those unused for {@code cacheExpire}; the same thread cleans the caches up
 * every round. Logs are written apart, in rounds of their own on a thread of their own, one log type after another, so
 * a log destination that is slow or cannot be reached never delays or fails the writing of entities.
 */
public final class GameData implements AutoCloseable {
    public static final Duration DEFAULT_FLUSH_INTERVAL = Duration.ofSeconds(1);
    public static final Duration DEFAULT_CACHE_EXPIRE = Duration.ofMinutes(30);
    public static final Duration DEFAULT_SHUTDOWN_TIMEOUT = Duration.ofSeconds(30);
    public static final int DEFAULT_BATCH_SIZE = 500;
    public static final int DEFAULT_WRITE_THREADS = 4;
    public static final int DEFAULT_LOG_QUEUE_CAPACITY = 100_000;
    private static final System.Logger LOG = System.getLogger("cn.managame.data");
    private final Map<Class<?>, Object> repositories;
    private final List<SingleRepository<?, ?>> singleRepositories;
    private final List<GroupRepository<?, ?>> groupRepositories;
    private final List<LogRepository<?>> logRepositories;
    /** What the repositories report to the builder's Metrics, removed from it on close. */
    private final List<Meter> meters = new ArrayList<>();
    /** Write the entities' changes and the logs, each in rounds of its own, on threads of its own. */
    private final ChangeWriter writer, logWriter;
    private final ScheduledThreadPoolExecutor scheduler, logScheduler;
    private final long shutdownTimeoutNanos;
    private volatile boolean closed;

    private GameData(Builder builder, Map<Class<?>, Object> repositories, ChangeWriter writer, ChangeWriter logWriter) {
        this.repositories = Map.copyOf(repositories);
        List<SingleRepository<?, ?>> singles = new ArrayList<>();
        List<GroupRepository<?, ?>> groups = new ArrayList<>();
        List<LogRepository<?>> logs = new ArrayList<>();
        for (Object repository : repositories.values()) {
            if (repository instanceof SingleRepository<?, ?> single) singles.add(single);
            if (repository instanceof GroupRepository<?, ?> group) groups.add(group);
            if (repository instanceof LogRepository<?> log) logs.add(log);
        }
        singleRepositories = List.copyOf(singles);
        groupRepositories = List.copyOf(groups);
        logRepositories = List.copyOf(logs);
        for (SingleRepository<?, ?> repository : singles) meters.addAll(repository.report(builder.metrics));
        for (GroupRepository<?, ?> repository : groups) meters.addAll(repository.report(builder.metrics));
        for (LogRepository<?> repository : logs) meters.addAll(repository.report(builder.metrics));
        if (builder.metrics != Metrics.noop()) {
            if (!singles.isEmpty() || !groups.isEmpty()) meters.addAll(DataMetrics.writer(builder.metrics, "entity", writer));
            if (!logs.isEmpty()) meters.addAll(DataMetrics.writer(builder.metrics, "log", logWriter));
        }
        this.writer = writer;
        this.logWriter = logWriter;
        long flushIntervalNanos = builder.flushInterval.toNanos();
        shutdownTimeoutNanos = builder.shutdownTimeout.toNanos();
        scheduler = singles.isEmpty() && groups.isEmpty() ? null : schedule("game-data", this::writeAndCleanUp, flushIntervalNanos);
        logScheduler = logs.isEmpty() ? null : schedule("game-data-log", this::writeLogs, flushIntervalNanos);
        LOG.log(System.Logger.Level.INFO, () -> "Game data started; " + (singles.size() + groups.size()) + " entity and " + logs.size()
                + " log repositories, written every " + builder.flushInterval + " on " + builder.writeThreads + " threads");
        repositories.forEach((type, repository) -> LOG.log(System.Logger.Level.DEBUG, () -> "Repository " + type.getName()));
    }

    public static Builder builder() { return new Builder(); }

    private static ScheduledThreadPoolExecutor schedule(String name, Runnable task, long interval) {
        var executor = new ScheduledThreadPoolExecutor(1, Thread.ofPlatform().name(name).factory());
        executor.scheduleWithFixedDelay(task, interval, interval, TimeUnit.NANOSECONDS);
        return executor;
    }

    /** The repository of this class, as registered with the builder. */
    public <R> R repository(Class<R> type) {
        Object repository = repositories.get(type);
        if (repository == null) throw new IllegalArgumentException("no repository " + type.getName());
        return type.cast(repository);
    }

    /**
     * Writes the waiting entity changes now, including one immediate retry for transient failures.
     * Throws {@link DataException} ({@code DATA_SAVE_FAILED}) if this round gave up any changes.
     */
    public void flush() {
        if (closed) throw new IllegalStateException("GameData is closed");
        int dropped = writer.writeAll().dropped();
        if (dropped > 0)
            throw new DataException(DATA_SAVE_FAILED, "flush handed " + dropped + " changes to the DataErrorHandler", null);
    }

    /**
     * Writes the waiting logs on this thread, including one immediate retry for transient failures.
     * Throws {@link DataException} ({@code DATA_LOG_SAVE_FAILED}) if this round gave up any logs.
     */
    public void flushLogs() {
        if (closed) throw new IllegalStateException("GameData is closed");
        int dropped = logWriter.writeAll().dropped();
        if (dropped > 0)
            throw new DataException(DATA_LOG_SAVE_FAILED, "flushLogs handed " + dropped + " logs to the DataErrorHandler", null);
    }

    /**
     * What each repository holds and what the rounds did with it since build, read now: repositories by id, grouped ones
     * and log repositories, each in the order registered. Any thread may call it, closed or not; each number is read on
     * its own, so they need not be from the same instant. Counting the changes waiting briefly takes each lock business
     * threads take to record one.
     */
    public DataStats stats() {
        List<EntityStats> entities = new ArrayList<>(singleRepositories.size() + groupRepositories.size());
        for (SingleRepository<?, ?> repository : singleRepositories) entities.add(repository.stats());
        for (GroupRepository<?, ?> repository : groupRepositories) entities.add(repository.stats());
        List<LogStats> logs = new ArrayList<>(logRepositories.size());
        for (LogRepository<?> repository : logRepositories) logs.add(repository.stats());
        return new DataStats(entities, logs);
    }

    /**
     * Refuses further changes and logs, then writes what is waiting, starting no new writes after
     * {@code shutdownTimeout}. Entities and logs write at once, on threads of their own, so neither takes
     * the other's time. Remaining entries go to the DataErrorHandler. If any were given up during close, close throws
     * {@link DataException} ({@code DATA_SAVE_FAILED}). Reads keep working, and {@link #stats()} too; what was reported
     * to the builder's Metrics is removed from it.
     * <p>
     * Close it once the business threads have stopped changing data and inserting logs, as the last step of shutting
     * down. A change made while it closes is written or refused, but a log inserted meanwhile may be left unwritten.
     */
    @Override public void close() {
        long droppedBefore;
        synchronized (this) {
            if (closed) return;
            // A round already running can give up rows before the final round gets its turn.
            droppedBefore = writer.dropped() + logWriter.dropped();
            long deadline = System.nanoTime() + shutdownTimeoutNanos;
            writer.refuseChanges(deadline);
            logWriter.refuseChanges(deadline);
            closed = true;
        }
        if (scheduler != null) scheduler.shutdown();
        Future<?> logs = logScheduler == null ? null : logScheduler.submit(() -> finish(logWriter));
        if (logScheduler != null) logScheduler.shutdown();
        try {
            finish(writer);
            if (logs != null) ChangeWriter.await(logs);
        } catch (ExecutionException e) {
            throw new DataException(DATA_SAVE_FAILED, "writing logs at close failed", e.getCause());
        } finally {
            meters.forEach(Meter::close);
        }
        long notWritten = writer.dropped() + logWriter.dropped() - droppedBefore;
        if (notWritten > 0)
            throw new DataException(DATA_SAVE_FAILED, notWritten + " changes and logs went to the DataErrorHandler during close", null);
        LOG.log(System.Logger.Level.INFO, "Game data closed");
    }

    private static void finish(ChangeWriter writer) {
        writer.writeAll();
        writer.dropAll(new IllegalStateException("GameData closed before this was written"));
        writer.shutdown();
    }

    /** Runs every flush interval on the scheduler's thread. */
    private void writeAndCleanUp() {
        try {
            if (!closed) writer.writeAll();
            for (SingleRepository<?, ?> repository : singleRepositories) repository.cleanUp();
            for (GroupRepository<?, ?> repository : groupRepositories) repository.cleanUp();
        } catch (Throwable e) {
            LOG.log(System.Logger.Level.ERROR, "data write round failed", e);
        }
    }

    /** Runs every flush interval on the log scheduler's thread, apart from the entities' rounds. */
    private void writeLogs() {
        try {
            if (!closed) logWriter.writeAll();
        } catch (Throwable e) {
            LOG.log(System.Logger.Level.ERROR, "log write round failed", e);
        }
    }

    public static final class Builder {
        /** Each repository class with the EntityMapper or LogWriter registered for it, in registration order. */
        private final Map<Class<?>, Object> registrations = new LinkedHashMap<>();
        /** The repository classes registered with preloadedRepositories. */
        private final Set<Class<?>> preloaded = new HashSet<>();
        private Duration flushInterval = DEFAULT_FLUSH_INTERVAL, cacheExpire = DEFAULT_CACHE_EXPIRE,
                shutdownTimeout = DEFAULT_SHUTDOWN_TIMEOUT;
        private int batchSize = DEFAULT_BATCH_SIZE, writeThreads = DEFAULT_WRITE_THREADS, logQueueCapacity = DEFAULT_LOG_QUEUE_CAPACITY;
        private DataErrorHandler errorHandler;
        private Metrics metrics = Metrics.noop();

        private Builder() {}

        /**
         * Repository classes whose entities {@code mapper} loads and writes, each directly extending SingleRepository or
         * GroupRepository with concrete type arguments and having a no-argument constructor; the builder creates them.
         */
        public Builder repositories(EntityMapper mapper, Collection<? extends Class<?>> types) {
            return register(Objects.requireNonNull(mapper, "mapper"), types);
        }

        /**
         * As {@link #repositories(EntityMapper, Collection)}, for tables kept whole in memory, such as guilds: build reads
         * every row through the mapper's {@code loadTable}, and entries never expire, whatever the
         * {@code cacheExpire}, so no read asks the database. Only for tables that fit.
         */
        public Builder preloadedRepositories(EntityMapper mapper, Collection<? extends Class<?>> types) {
            repositories(mapper, types);
            preloaded.addAll(types);
            return this;
        }

        /** Log repository classes whose logs {@code writer} writes, each directly extending LogRepository. */
        public Builder logRepositories(LogWriter writer, Collection<? extends Class<?>> types) {
            return register(Objects.requireNonNull(writer, "writer"), types);
        }

        /** How often changes are written; a crash loses about this much. 1 second by default. */
        public Builder flushInterval(Duration interval) {
            flushInterval = positive(interval, "flushInterval");
            return this;
        }

        /** Maximum changes or logs per batch, 500 by default. */
        public Builder batchSize(int size) {
            batchSize = positive(size, "batchSize");
            return this;
        }

        /** Entity types written at once; 4 by default. Logs are written on a thread of their own, one type after another. */
        public Builder writeThreads(int threads) {
            writeThreads = positive(threads, "writeThreads");
            return this;
        }

        /** How long an entity or group stays in memory unused; 30 minutes by default. */
        public Builder cacheExpire(Duration expire) {
            cacheExpire = positive(expire, "cacheExpire");
            return this;
        }

        /** How long close may start new writes. Defaults to 30 seconds. */
        public Builder shutdownTimeout(Duration timeout) {
            Objects.requireNonNull(timeout, "shutdownTimeout");
            if (timeout.isNegative()) throw new IllegalArgumentException("shutdownTimeout must not be negative");
            shutdownTimeout = timeout;
            return this;
        }

        /** Logs one LogRepository holds waiting at most; more are refused. 100,000 by default. */
        public Builder logQueueCapacity(int capacity) {
            logQueueCapacity = positive(capacity, "logQueueCapacity");
            return this;
        }

        /**
         * Receives every change and log given up on, such as those close could not write while the database was down.
         * Required: logging them loses them, so save them where they can be written again, such as a local file.
         */
        public Builder errorHandler(DataErrorHandler handler) {
            errorHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Where the repositories report, by entity type and by log type, what {@link GameData#stats()} reads: what each
         * cache holds, hits, misses, loads and drops, and the changes and logs waiting, written, refused, failed and
         * given up on. {@link Metrics#noop()} by default. All of it is counted already and read when the backend
         * collects, so a read, a change or a write costs what it did without metrics.
         */
        public Builder metrics(Metrics metrics) {
            this.metrics = Objects.requireNonNull(metrics, "metrics");
            return this;
        }

        /**
         * Reads every entity class, has each mapper and writer prepare for its types, loads the preloaded tables, then
         * starts writing. Saved collection fields must be initialized with concurrent collections. A class
         * that does not fit throws IllegalArgumentException, a missing setting
         * IllegalStateException, what a mapper or writer throws while preparing comes out as it is, and a table that
         * cannot be loaded throws DataException ({@code DATA_LOAD_FAILED}); nothing is started then.
         */
        public GameData build() {
            if (registrations.isEmpty()) throw new IllegalStateException("no repositories");
            if (errorHandler == null) throw new IllegalStateException("no errorHandler: changes given up on would be lost");
            Map<Class<?>, Object> repositories = new LinkedHashMap<>();
            Set<Class<?>> entityClasses = new HashSet<>();
            List<ChangeSet> changeSets = new ArrayList<>();
            Map<LogRepository<?>, LogQueue> logRepositories = new LinkedHashMap<>();
            List<Runnable> preloads = new ArrayList<>();
            for (Map.Entry<Class<?>, Object> registration : registrations.entrySet()) {
                Class<?> type = registration.getKey();
                if (!(type.getGenericSuperclass() instanceof ParameterizedType superclass))
                    throw new IllegalArgumentException(type.getName() + " must directly extend SingleRepository, GroupRepository or LogRepository");
                Type base = superclass.getRawType();
                Type[] arguments = superclass.getActualTypeArguments();
                if (!(arguments[arguments.length - 1] instanceof Class<?> entityClass))
                    throw new IllegalArgumentException(type.getName() + " needs a concrete entity class");
                if (!entityClasses.add(entityClass)) throw new IllegalArgumentException(entityClass.getName() + " has two repositories");
                Object repository = newInstance(type);
                repositories.put(type, repository);
                if (registration.getValue() instanceof LogWriter logWriter) {
                    // A log is never loaded back, so any class will do, records included; its writer decides what it reads.
                    if (base != LogRepository.class) throw new IllegalArgumentException(type.getName() + " is registered with a LogWriter but is no LogRepository");
                    logRepositories.put((LogRepository<?>) repository, new LogQueue(entityClass, logWriter, logQueueCapacity));
                    continue;
                }
                EntityMapper mapper = (EntityMapper) registration.getValue();
                EntityType entityType = EntityType.of(entityClass);
                EntityKeys keys = validateKeys(type, superclass, entityType);
                ChangeSet changes = new ChangeSet(keys, mapper);
                changeSets.add(changes);
                boolean preload = preloaded.contains(type);
                if (repository instanceof SingleRepository<?, ?> byId) {
                    byId.bind(changes, cacheExpire, preload);
                    if (preload) preloads.add(() -> preload(mapper, entityType, byId::preload));
                } else {
                    GroupRepository<?, ?> inGroups = (GroupRepository<?, ?>) repository;
                    inGroups.bind(changes, cacheExpire, preload);
                    if (preload) preloads.add(() -> preload(mapper, entityType, inGroups::preload));
                }
            }
            // Check log mappings and their application-owned tables before entity mappers can create tables.
            logRepositories.values().forEach(LogQueue::prepare);
            changeSets.forEach(changes -> changes.mapper().prepare(changes.type()));
            preloads.forEach(Runnable::run);
            // One failure at a time, whether the entities' writer, the logs' or a business thread reports it.
            DataErrorHandler handler = errorHandler;
            DataErrorHandler oneAtATime = new DataErrorHandler() {
                @Override public synchronized void onError(DataFailure failure) { handler.onError(failure); }
            };
            ChangeWriter writer = new ChangeWriter(changeSets, List.of(), batchSize, writeThreads, oneAtATime, metrics != Metrics.noop());
            // Logs have a writer of their own, on the log scheduler's thread, so their destination never holds up entities.
            ChangeWriter logWriter = new ChangeWriter(List.of(), List.copyOf(logRepositories.values()), batchSize, 1, oneAtATime, metrics != Metrics.noop());
            logRepositories.forEach((repository, queue) -> repository.bind(queue, logWriter));
            return new GameData(this, repositories, writer, logWriter);
        }

        private static EntityKeys validateKeys(Class<?> repository, ParameterizedType superclass, EntityType type) {
            boolean single = superclass.getRawType() == SingleRepository.class;
            if (!single && superclass.getRawType() != GroupRepository.class)
                throw new IllegalArgumentException(repository.getName() + " is registered with an EntityMapper but is no SingleRepository or GroupRepository");
            if (type.id() == null || type.groupKeys().isEmpty() != single || type.mapKeys().isEmpty() != single)
                throw new IllegalArgumentException(type + (single ? " needs one @Id and no @GroupKey or @MapKey"
                        : " needs one @Id, a @GroupKey and a @MapKey"));
            EntityKeys keys = new EntityKeys(type);
            Type key = superclass.getActualTypeArguments()[0];
            if (key != keys.keyType())
                throw new IllegalArgumentException(repository.getName() + " must be keyed by " + keys.keyType().getSimpleName() + ", not " + key.getTypeName());
            return keys;
        }

        private static void preload(EntityMapper mapper, EntityType type, Consumer<List<Object>> populate) {
            long start = System.nanoTime();
            List<Object> rows;
            try {
                rows = Objects.requireNonNull(mapper.loadTable(type), "loadTable returned null");
            } catch (Exception e) {
                throw new DataException(DATA_LOAD_FAILED, "cannot load the table of " + type.entityClass().getSimpleName(), e);
            }
            populate.accept(rows);
            LOG.log(System.Logger.Level.INFO, () -> "Preloaded " + rows.size() + " " + type.entityClass().getSimpleName() + " in "
                    + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) + " ms");
        }

        private Builder register(Object target, Collection<? extends Class<?>> types) {
            for (Class<?> type : types)
                if (registrations.putIfAbsent(Objects.requireNonNull(type, "repository"), target) != null)
                    throw new IllegalArgumentException("repository registered twice: " + type.getName());
            return this;
        }

        private static Object newInstance(Class<?> type) {
            try {
                return MethodHandles.privateLookupIn(type, MethodHandles.lookup())
                        .findConstructor(type, MethodType.methodType(void.class)).invoke();
            } catch (Throwable e) {
                throw new IllegalArgumentException(type.getName() + " needs a no-argument constructor", e);
            }
        }

        private static Duration positive(Duration value, String name) {
            Objects.requireNonNull(value, name);
            if (value.isNegative() || value.isZero()) throw new IllegalArgumentException(name + " must be positive");
            return value;
        }

        private static int positive(int value, String name) {
            if (value <= 0) throw new IllegalArgumentException(name + " must be positive");
            return value;
        }
    }
}
