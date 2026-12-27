package cn.managame.data.spi;

import cn.managame.data.internal.WriteFailures;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.util.ConcurrentModificationException;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/** The default of {@link EntityMapper#isRetryable} and {@link LogWriter#isRetryable}, for a mapper or writer to build on. */
public final class RetryableFailures {
    private RetryableFailures() {}

    /**
     * Whether {@code failure}, or anything in its causes, is a lost or refused connection, a timeout, a deadlock or
     * lock wait, or a collection changed while it was read. Constraint violations, values too large, SQL errors and
     * values that cannot be encoded are the data's, which writing again does not fix.
     */
    public static boolean isRetryable(Throwable failure) {
        return isRetryable(failure, cause -> false);
    }

    /** Also tests each cause, suppressed failure and chained SQL exception with the backend's own rule. */
    public static boolean isRetryable(Throwable failure, Predicate<Throwable> backend) {
        Throwable match = WriteFailures.find(failure, cause -> cause instanceof ConcurrentModificationException
                || cause instanceof TimeoutException || cause instanceof SocketException || cause instanceof SocketTimeoutException
                || cause instanceof HttpTimeoutException || cause instanceof SQLTransientException
                || cause instanceof SQLRecoverableException || cause instanceof SQLNonTransientConnectionException
                || backend.test(cause));
        return match != null && !(match instanceof UnknownWriteResultException);
    }
}
