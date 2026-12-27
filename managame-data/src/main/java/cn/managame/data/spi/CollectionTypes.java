package cn.managame.data.spi;

import java.lang.reflect.Field;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.lang.reflect.WildcardType;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;

/** Validates collection instances and resolves the type a codec should construct, once at registration. */
final class CollectionTypes {
    private CollectionTypes() {}

    static Type valueType(Field field, Object entity, Object value) {
        Type declared = field.getGenericType();
        if (field.getDeclaringClass() != entity.getClass())
            declared = substitute(declared, bindings(entity.getClass(), field.getDeclaringClass()));
        Class<?> initial = value == null ? null : value.getClass();
        if (isCollection(field.getType()) || initial != null && isCollection(initial))
            checkCollection(field, value, new IdentityHashMap<>());
        return decodingType(field, declared, initial);
    }

    private static boolean isCollection(Class<?> type) {
        return Map.class.isAssignableFrom(type) || Collection.class.isAssignableFrom(type);
    }

    private static void checkCollection(Field field, Object value, IdentityHashMap<Object, Boolean> checked) {
        if (checked.put(value, Boolean.TRUE) != null) return;
        requireConcurrent(field, value == null ? null : value.getClass());
        if (value instanceof ConcurrentHashMap.KeySetView<?, ?> keys && keys.getMappedValue() == null)
            throw new IllegalArgumentException(field + " needs a writable concurrent set, use ConcurrentHashMap.newKeySet()");
        Collection<?> elements = value instanceof Map<?, ?> map ? map.values() : (Collection<?>) value;
        for (Object element : elements)
            if (element instanceof Map<?, ?> || element instanceof Collection<?>) checkCollection(field, element, checked);
    }

    /** A synchronized wrapper still needs its lock held for iteration by the writer. */
    static void requireConcurrent(Field field, Class<?> actual) {
        if (concurrent(actual)) return;
        Class<?> kind = actual == null ? field.getType() : actual;
        String example = Map.class.isAssignableFrom(kind) ? "ConcurrentHashMap" : Set.class.isAssignableFrom(kind)
                ? "CopyOnWriteArraySet" : Queue.class.isAssignableFrom(kind) ? "ConcurrentLinkedQueue" : "CopyOnWriteArrayList";
        throw new IllegalArgumentException(field.getDeclaringClass().getName() + "." + field.getName()
                + " must use a concurrent collection such as " + example + ", found "
                + (actual == null ? "an uninitialized field" : actual.getName()));
    }

    private static boolean concurrent(Class<?> actual) {
        return actual != null && (ConcurrentMap.class.isAssignableFrom(actual)
                || CopyOnWriteArrayList.class.isAssignableFrom(actual) || CopyOnWriteArraySet.class.isAssignableFrom(actual)
                || ConcurrentSkipListSet.class.isAssignableFrom(actual) || ConcurrentHashMap.KeySetView.class.isAssignableFrom(actual)
                || BlockingQueue.class.isAssignableFrom(actual) || ConcurrentLinkedQueue.class.isAssignableFrom(actual)
                || ConcurrentLinkedDeque.class.isAssignableFrom(actual));
    }

    private static Type decodingType(Field field, Type type, Class<?> initial) {
        if (type instanceof TypeVariable<?> || type instanceof WildcardType)
            throw new IllegalArgumentException(field + " needs a concrete element type, found " + type);
        Class<?> raw = rawClass(type);
        if (raw == null) return type;
        if (!isCollection(raw)) {
            if (initial == null || initial == raw) return type;
            if (isCollection(initial)) return null;
            if (initial.getTypeParameters().length == 0) return initial;
            if (type instanceof ParameterizedType p && initial.getTypeParameters().length == p.getActualTypeArguments().length)
                return new SimpleParameterizedType(initial, p.getActualTypeArguments());
            return type;
        }

        Class<?> implementation = initial == null ? concurrentType(field, raw) : initial;
        // A subclass can bind, reorder or nest its parameters. Decode its JDK base and fill the initial instance.
        while (concurrent(implementation.getSuperclass())) implementation = implementation.getSuperclass();
        if (implementation == ConcurrentHashMap.KeySetView.class) implementation = CopyOnWriteArrayList.class;
        requireConcurrent(field, implementation);
        if (initial == null && !raw.isAssignableFrom(implementation))
            throw new IllegalArgumentException(field + " cannot restore nested collection " + raw.getName());

        if (type instanceof Class<?> && initial != null && initial.getTypeParameters().length == 0) {
            type = initial;
            raw = initial;
        }
        Type[] arguments = type instanceof ParameterizedType p ? p.getActualTypeArguments() : new Type[0];
        if (raw == ConcurrentHashMap.KeySetView.class && arguments.length == 2) arguments = new Type[]{arguments[0]};
        else if (raw != implementation && !raw.isInterface() && implementation.isAssignableFrom(raw)) {
            var bindings = bindings(type, implementation);
            var parameters = implementation.getTypeParameters();
            arguments = new Type[parameters.length];
            for (int i = 0; i < arguments.length; i++) arguments[i] = substitute(parameters[i], bindings);
        }
        // Do not apply natural ordering before the entity's own comparator.
        if (initial != null && implementation == ConcurrentSkipListSet.class) implementation = CopyOnWriteArrayList.class;
        if (initial != null && implementation == ConcurrentSkipListMap.class) implementation = ConcurrentHashMap.class;
        // Only an application codec can know what an untyped element represents.
        if (arguments.length == 0) return null;
        if (arguments.length != implementation.getTypeParameters().length)
            throw new IllegalArgumentException(field + " cannot resolve collection type " + type);
        int element = arguments.length - 1;
        if (arguments[element] == Object.class) return null;
        arguments[element] = decodingType(field, arguments[element], null);
        if (arguments[element] == null) return null;
        return new SimpleParameterizedType(implementation, arguments);
    }

    private static Map<TypeVariable<?>, Type> bindings(Type type, Class<?> base) {
        Map<TypeVariable<?>, Type> bindings = new HashMap<>();
        for (Class<?> raw = rawClass(type); raw != null; raw = rawClass(type)) {
            if (type instanceof ParameterizedType p) {
                var parameters = raw.getTypeParameters();
                Type[] values = p.getActualTypeArguments();
                for (int i = 0; i < parameters.length; i++) bindings.put(parameters[i], substitute(values[i], bindings));
            }
            if (raw == base) break;
            type = raw.getGenericSuperclass();
        }
        return bindings;
    }

    private static Class<?> rawClass(Type type) {
        return type instanceof ParameterizedType p ? (Class<?>) p.getRawType() : type instanceof Class<?> c ? c : null;
    }

    private static Type substitute(Type type, Map<TypeVariable<?>, Type> bindings) {
        if (type instanceof TypeVariable<?> variable) return bindings.getOrDefault(variable, variable);
        if (!(type instanceof ParameterizedType p)) return type;
        Type[] arguments = p.getActualTypeArguments();
        for (int i = 0; i < arguments.length; i++) arguments[i] = substitute(arguments[i], bindings);
        return new SimpleParameterizedType((Class<?>) p.getRawType(), arguments);
    }

    private static Class<?> concurrentType(Field field, Class<?> declared) {
        if (declared.isAssignableFrom(ConcurrentHashMap.class)) return ConcurrentHashMap.class;
        if (declared.isAssignableFrom(CopyOnWriteArrayList.class)) return CopyOnWriteArrayList.class;
        if (declared.isAssignableFrom(CopyOnWriteArraySet.class)) return CopyOnWriteArraySet.class;
        requireConcurrent(field, declared);
        return declared;
    }

    private record SimpleParameterizedType(Class<?> rawType, Type[] arguments) implements ParameterizedType {
        @Override public Type[] getActualTypeArguments() { return arguments.clone(); }
        @Override public Type getRawType() { return rawType; }
        @Override public Type getOwnerType() { return rawType.getDeclaringClass(); }

        @Override public boolean equals(Object other) {
            return other instanceof ParameterizedType type && rawType.equals(type.getRawType())
                    && Objects.equals(getOwnerType(), type.getOwnerType())
                    && Arrays.equals(arguments, type.getActualTypeArguments());
        }

        @Override public int hashCode() {
            return Arrays.hashCode(arguments) ^ Objects.hashCode(getOwnerType()) ^ rawType.hashCode();
        }

        @Override public String toString() {
            StringBuilder name = new StringBuilder(rawType.getName()).append('<');
            for (int i = 0; i < arguments.length; i++) name.append(i == 0 ? "" : ", ").append(arguments[i].getTypeName());
            return name.append('>').toString();
        }
    }
}
