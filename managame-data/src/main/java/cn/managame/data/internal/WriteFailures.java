package cn.managame.data.internal;

import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.sql.SQLException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLRecoverableException;
import java.sql.SQLTransientException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

/** One traversal for common failures and a backend's extra checks. Internal, not API. */
public final class WriteFailures {
    private WriteFailures() {}

    public static boolean isRetryable(Throwable failure, Predicate<Throwable> backend) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> causes = new ArrayDeque<>();
        causes.add(failure);
        while (!causes.isEmpty()) {
            Throwable cause = causes.poll();
            if (!seen.add(cause)) continue;
            if (backend.test(cause) || cause instanceof ConcurrentModificationException || cause instanceof TimeoutException
                    || cause instanceof SocketException || cause instanceof SocketTimeoutException
                    || cause instanceof HttpTimeoutException || cause instanceof SQLTransientException
                    || cause instanceof SQLRecoverableException || cause instanceof SQLNonTransientConnectionException)
                return true;
            if (cause instanceof SQLException sql) {
                String state = sql.getSQLState();
                // 08: connection exception; 40: transaction rollback (deadlock, serialization)
                if (state != null && (state.startsWith("08") || state.startsWith("40"))) return true;
                if (sql.getNextException() != null) causes.add(sql.getNextException());
            }
            if (cause.getCause() != null) causes.add(cause.getCause());
            for (Throwable suppressed : cause.getSuppressed()) causes.add(suppressed);
        }
        return false;
    }
}
