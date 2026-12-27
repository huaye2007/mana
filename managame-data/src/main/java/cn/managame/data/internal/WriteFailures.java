package cn.managame.data.internal;

import cn.managame.data.spi.UnknownWriteResultException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.function.Predicate;

/** Finds a write failure through wrappers, suppressed errors and JDBC chains. Not API. */
public final class WriteFailures {
    private WriteFailures() {}

    /** An uncertain result takes precedence over any retryable cause, even from another branch. */
    public static Throwable find(Throwable failure, Predicate<Throwable> retryable) {
        if (failure instanceof UnknownWriteResultException) return failure;
        if (failure.getCause() == null && failure.getSuppressed().length == 0
                && (!(failure instanceof SQLException sql) || sql.getNextException() == null))
            return retryable.test(failure) ? failure : null;

        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        var causes = new ArrayList<Throwable>();
        causes.add(failure);
        Throwable match = null;
        for (int i = 0; i < causes.size(); i++) {
            Throwable cause = causes.get(i);
            if (!seen.add(cause)) continue;
            if (cause instanceof UnknownWriteResultException) return cause;
            if (match == null && retryable.test(cause)) match = cause;
            if (cause instanceof SQLException sql && sql.getNextException() != null) causes.add(sql.getNextException());
            if (cause.getCause() != null) causes.add(cause.getCause());
            Collections.addAll(causes, cause.getSuppressed());
        }
        return match;
    }
}
