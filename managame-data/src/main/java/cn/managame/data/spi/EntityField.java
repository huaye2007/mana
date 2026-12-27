package cn.managame.data.spi;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Type;
import java.util.Collection;
import java.util.Map;
import java.util.SortedMap;
import java.util.SortedSet;

/** One saved field of an entity or log, read and written through method handles prepared once. */
public final class EntityField {
    private final Field field;
    private final Type valueType;
    private final Class<?> initialClass;
    private final Object primitiveDefault;
    private final MethodHandle getter, setter, integralGetter;

    /** @param newInstance an instance made by the class's no-argument constructor */
    EntityField(Field field, Object newInstance) {
        this.field = field;
        try {
            MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(field.getDeclaringClass(), MethodHandles.lookup());
            MethodHandle read = lookup.unreflectGetter(field);
            getter = read.asType(MethodType.methodType(Object.class, Object.class));
            integralGetter = field.getType().isPrimitive() && EntityType.isKeyType(EntityType.boxed(field.getType()))
                    ? read.asType(MethodType.methodType(long.class, Object.class)) : null;
            setter = lookup.unreflectSetter(field).asType(MethodType.methodType(void.class, Object.class, Object.class));
        } catch (IllegalAccessException e) {
            throw new IllegalArgumentException("cannot access " + field, e);
        }
        Object initialValue = get(newInstance);
        initialClass = initialValue == null ? null : initialValue.getClass();
        primitiveDefault = field.getType().isPrimitive() ? initialValue : null;
        valueType = CollectionTypes.valueType(field, newInstance, initialValue);
    }

    /** The Java field, for its annotations. */
    public Field field() { return field; }

    public String name() { return field.getName(); }

    public Class<?> type() { return field.getType(); }

    /** The class of the constructor's initial value, or null for an uninitialized reference. */
    public Class<?> initialClass() { return initialClass; }

    /** The boxed value the constructor assigns to a primitive, or null for a reference field. */
    public Object primitiveDefault() { return primitiveDefault; }

    /**
     * The type to decode into, including the concrete concurrent types of nested collections.
     * Always pass the result to {@link #set}. Sorted collections decode without imposing natural order first.
     * @throws IllegalArgumentException if a raw collection or Object element needs a field-specific codec
     */
    public Type valueType() {
        if (valueType == null) throw new IllegalArgumentException(field + " needs a concrete element type or a field-specific codec");
        return valueType;
    }

    public Object get(Object entity) {
        try {
            return (Object) getter.invokeExact(entity);
        } catch (Throwable e) {
            throw new IllegalStateException("cannot read " + field, e);
        }
    }

    /** Compares a checked key without boxing a primitive again on every update, load or write. */
    public boolean matchesKey(Object entity, Object key) {
        if (integralGetter == null) return key.equals(get(entity));
        try {
            return (long) integralGetter.invokeExact(entity) == ((Number) key).longValue();
        } catch (Throwable e) {
            throw new IllegalStateException("cannot read " + field, e);
        }
    }

    /** Sets the field. Rejects null for a primitive and ordinary collections returned by a codec. */
    public void set(Object entity, Object value) {
        if (value == null) {
            if (field.getType().isPrimitive()) throw new IllegalArgumentException("null for primitive field " + field);
        } else if (value instanceof Map<?, ?> || value instanceof Collection<?>) {
            if (value.getClass() != initialClass) CollectionTypes.requireConcurrent(field, value.getClass());
            // Keep the constructor's specialized implementation or ordering.
            if (initialClass != null && (!initialClass.isInstance(value) || value instanceof SortedMap<?, ?> || value instanceof SortedSet<?>)
                    && fillCollection(get(entity), value)) return;
        }
        try {
            setter.invokeExact(entity, value);
        } catch (Throwable e) {
            throw new IllegalStateException("cannot set " + field, e);
        }
    }

    @SuppressWarnings("unchecked")
    private boolean fillCollection(Object target, Object value) {
        if (target == value) return true;
        if (target instanceof Map<?, ?> map && value instanceof Map<?, ?> entries) {
            map.clear();
            ((Map<Object, Object>) map).putAll(entries);
            if (map instanceof SortedMap<?, ?> && map.size() != entries.size())
                throw new IllegalArgumentException(field + " comparator merged distinct map keys");
            return true;
        }
        if (target instanceof Collection<?> collection && value instanceof Collection<?> elements) {
            collection.clear();
            ((Collection<Object>) collection).addAll(elements);
            return true;
        }
        return false;
    }
}
