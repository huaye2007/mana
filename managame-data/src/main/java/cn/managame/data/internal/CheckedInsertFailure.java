package cn.managame.data.internal;

/**
 * A mapper has already checked the id of a rejected single insert. Block later writes if the row
 * exists or the check itself failed. The underlying cause determines retry and reaches the handler.
 * Not API.
 */
public final class CheckedInsertFailure extends RuntimeException {
    final boolean blockWrites;

    public CheckedInsertFailure(Throwable cause, boolean blockWrites) {
        super(null, cause, false, false);
        this.blockWrites = blockWrites;
    }
}
