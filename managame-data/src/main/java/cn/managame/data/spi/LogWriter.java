package cn.managame.data.spi;

import cn.managame.data.GameData;
import java.util.List;

/**
 * Writes logs wherever the application keeps them: a database through {@code cn.managame.data.mysql.MysqlLogWriter},
 * or a log service over HTTP, written as a lambda. One instance serves every log type registered with it through
 * {@link GameData.Builder#logRepositories(LogWriter, java.util.Collection)}.
 *
 * <pre>{@code
 * LogWriter reporter = (logType, logs) -> logService.post(logType.getSimpleName(), json.encode(logs));
 * }</pre>
 *
 * <p>One log writer thread handles each GameData's log queues in order. A manual flush runs on its caller.
 */
@FunctionalInterface
public interface LogWriter {
    /**
     * Writes a batch in insertion order. Use a transaction or idempotent writes. Throw
     * {@link UnknownWriteResultException} when replaying an unconfirmed write could duplicate logs.
     */
    void write(Class<?> logType, List<Object> logs) throws Exception;

    /** Prepares to write logs of {@code logType}, once per type while GameData is built; throws when it cannot. */
    default void prepare(Class<?> logType) {}

    /**
     * Whether to retry the batch once immediately, for example after HTTP 503. By default this includes
     * connection errors, timeouts and JDBC rollbacks. Rejected batches are tried one log at a time in order.
     * Final failures go to the DataErrorHandler.
     */
    default boolean isRetryable(Throwable failure) { return RetryableFailures.isRetryable(failure); }
}
