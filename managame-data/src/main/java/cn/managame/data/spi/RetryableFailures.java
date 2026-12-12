package cn.managame.data.spi;

import cn.managame.data.internal.WriteFailures;

/** The default of {@link EntityMapper#isRetryable} and {@link LogWriter#isRetryable}, for a mapper or writer to build on. */
public final class RetryableFailures {
    private RetryableFailures() {}

    /**
     * Whether {@code failure}, or anything in its causes, is a lost or refused connection, a timeout, a deadlock or
     * lock wait, or a collection changed while it was read. Constraint violations, values too large, SQL errors and
     * values that cannot be encoded are the data's, which writing again does not fix.
     */
    public static boolean isRetryable(Throwable failure) {
        return WriteFailures.isRetryable(failure, cause -> false);
    }
}
