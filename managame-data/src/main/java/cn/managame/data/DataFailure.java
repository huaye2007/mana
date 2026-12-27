package cn.managame.data;

import cn.managame.FrameworkErrorCodes;

/**
 * A change or log the framework gave up saving: {@code errorCode} is {@link FrameworkErrorCodes#DATA_SAVE_FAILED}
 * for entities and {@link FrameworkErrorCodes#DATA_LOG_SAVE_FAILED} for logs. {@code value} is the entity (its
 * recorded {@code @Id} if absent or its id no longer matches) or the log, still shared with the application: copy what you need
 * before handing it to another thread. A {@link cn.managame.data.spi.UnknownWriteResultException} means
 * the destination may have applied the write. Check its state before replaying the operation.
 */
public record DataFailure(int errorCode, Class<?> entityType, DataOperation operation, Object value, Throwable cause) {}
