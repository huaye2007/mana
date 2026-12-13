package cn.managame.data.spi;

/**
 * The destination may have applied the write, and replaying it could do harm. Throw this from
 * {@link EntityMapper#write} or {@link LogWriter#write} to report the batch without retrying or splitting it.
 */
public final class UnknownWriteResultException extends RuntimeException {
    public UnknownWriteResultException(Throwable cause) {
        super("Write may have succeeded", cause);
    }
}
