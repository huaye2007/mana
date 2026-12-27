package cn.managame.data.spi;

/** A change of one row waiting to be written, as an {@link EntityMapper} receives it in a batch. */
public interface Change {
    /** The entity's {@code @Id}. */
    Object id();

    /** The entity, to be read now for its current state; null only for a delete by id of an entity not in memory. */
    Object entity();

    /**
     * The value to write for a field of the type passed to {@link EntityMapper#write}.
     * Repository changes keep the recorded keys even while a callback is modifying the live entity.
     * Other fields are read at write time. For deletes use {@link #id()} only.
     */
    default Object value(EntityType type, EntityField field) { return field.get(entity()); }
}
