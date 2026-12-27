package cn.managame.data;

import java.util.Arrays;
import java.util.Objects;

/**
 * The key of a group: the values of its entities' {@code @GroupKey} fields, in their order, such as
 * {@code GroupKeys.of(playerId)}. Equal values make equal keys.
 */
public final class GroupKeys {
    /** A single key directly, or the components of a composite key. */
    private final Object value;
    private final int hash;

    private GroupKeys(Object[] values) {
        if (values.length == 0) throw new IllegalArgumentException("a group key needs at least one value");
        if (values.length == 1 && !(values[0] instanceof Object[])) {
            value = Objects.requireNonNull(values[0], "group key value");
            hash = 31 + value.hashCode();
        } else {
            for (Object part : values) Objects.requireNonNull(part, "group key value");
            value = values;
            hash = Arrays.hashCode(values);
        }
    }

    /** The key made of {@code values}; a composite key keeps the array, so do not change it afterwards. */
    public static GroupKeys of(Object... values) { return new GroupKeys(values); }

    public int size() { return value instanceof Object[] parts ? parts.length : 1; }

    public Object valueAt(int index) {
        if (value instanceof Object[] parts) return parts[index];
        if (index != 0) throw new ArrayIndexOutOfBoundsException(index);
        return value;
    }

    @Override public int hashCode() { return hash; }

    @Override public boolean equals(Object other) {
        if (this == other) return true;
        if (!(other instanceof GroupKeys key) || hash != key.hash) return false;
        if (value instanceof Object[] parts) return key.value instanceof Object[] otherParts && Arrays.equals(parts, otherParts);
        return value.equals(key.value);
    }

    @Override public String toString() {
        return value instanceof Object[] parts ? Arrays.toString(parts) : "[" + value + "]";
    }
}
