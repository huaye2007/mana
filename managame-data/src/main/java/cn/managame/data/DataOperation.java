package cn.managame.data;

/**
 * What a save does to a row. DELETE_INSERT replaces a row when a pending delete and an insert of the same
 * {@code @Id} merge before the write. Retrying a failed INSERT keeps the original operation.
 */
public enum DataOperation { INSERT, UPDATE, DELETE, DELETE_INSERT, LOG_INSERT }
