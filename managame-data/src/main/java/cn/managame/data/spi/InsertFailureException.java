package cn.managame.data.spi;

import java.util.Objects;
import java.util.function.IntConsumer;

/**
 * An ordered insert failed after encoding. Only a definitively successful prefix may be counted as inserted.
 * Give the writer the original encoded batch and individual rows to retry on this thread, during this round.
 * A zero prefix permits the usual transient retry. The cause determines whether a write can be replayed.
 */
public final class InsertFailureException extends RuntimeException {
    /** Result of looking up the id after a rejected individual insert. */
    public enum IdCheck { UNCHECKED, ABSENT, PRESENT, FAILED }

    private final IdCheck idCheck;
    private final int inserted;
    private final Runnable retry;
    private final IntConsumer retryOne;

    public InsertFailureException(Throwable cause, int inserted, Runnable retry, IntConsumer retryOne) {
        this(cause, inserted, retry, retryOne, IdCheck.UNCHECKED);
    }

    /** A duplicate was rejected. Only retry the id lookup, keeping the original encoded row. */
    public InsertFailureException(Throwable cause, IdCheck idCheck, Runnable retryCheck) {
        this(cause, 0, retryCheck, ignored -> retryCheck.run(), idCheck);
    }

    private InsertFailureException(Throwable cause, int inserted, Runnable retry, IntConsumer retryOne, IdCheck idCheck) {
        super(Objects.requireNonNull(cause, "cause"));
        this.idCheck = Objects.requireNonNull(idCheck, "idCheck");
        if (inserted < 0) throw new IllegalArgumentException("negative inserted count");
        this.inserted = inserted;
        this.retry = Objects.requireNonNull(retry, "retry");
        this.retryOne = Objects.requireNonNull(retryOne, "retryOne");
    }

    /** A present id or a failed lookup blocks subsequent writes. */
    public IdCheck idCheck() { return idCheck; }

    /** Number of consecutive rows confirmed written from the start of the batch. */
    public int inserted() { return inserted; }

    /** Retry the batch when no rows have been confirmed. */
    public void retry() { retry.run(); }

    /** Retry one row by its zero-based index in the original batch. */
    public void retryOne(int index) { retryOne.accept(index); }
}
