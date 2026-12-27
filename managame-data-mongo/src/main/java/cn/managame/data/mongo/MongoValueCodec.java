package cn.managame.data.mongo;

import cn.managame.data.spi.EntityType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Function;
import java.util.function.Supplier;
import org.bson.BsonArray;
import org.bson.BsonBinary;
import org.bson.BsonBoolean;
import org.bson.BsonDocument;
import org.bson.BsonDocumentReader;
import org.bson.BsonDocumentWriter;
import org.bson.BsonDouble;
import org.bson.BsonInt32;
import org.bson.BsonInt64;
import org.bson.BsonNull;
import org.bson.BsonString;
import org.bson.BsonType;
import org.bson.BsonValue;
import org.bson.codecs.BooleanCodec;
import org.bson.codecs.ByteArrayCodec;
import org.bson.codecs.Codec;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.DoubleCodec;
import org.bson.codecs.EncoderContext;
import org.bson.codecs.IntegerCodec;
import org.bson.codecs.LongCodec;
import org.bson.codecs.StringCodec;
import org.bson.codecs.configuration.CodecRegistry;

/**
 * One field's value as BSON. Collections and maps are arrays and documents of their elements, decoded using the
 * collection type chosen by EntityField. Other types use the database's codec registry, where an application
 * registers its own classes. A long, int, boolean, double, String or byte[] the driver's own codec would write is made
 * into its BSON value at once, without going through that codec.
 */
interface MongoValueCodec {
    BsonValue encode(Object value);

    Object decode(BsonValue value);

    /** BsonDocument delegates to a LinkedHashMap with the default load factor. */
    static int capacity(int fields) { return (int) Math.ceil(fields / 0.75); }

    static MongoValueCodec of(Type type, CodecRegistry registry) {
        if (type instanceof ParameterizedType parameterized && parameterized.getRawType() instanceof Class<?> rawType) {
            Type[] arguments = parameterized.getActualTypeArguments();
            if (Collection.class.isAssignableFrom(rawType)) return collectionCodec(rawType, of(arguments[0], registry));
            if (Map.class.isAssignableFrom(rawType)) return mapCodec(rawType, arguments[0], of(arguments[1], registry));
            throw new IllegalArgumentException("a generic Mongo field must be a collection or a map: " + type);
        }
        if (!(type instanceof Class<?> rawType)) throw new IllegalArgumentException("Mongo fields need a concrete type: " + type);
        Class<?> boxed = EntityType.boxed(rawType);
        if (boxed == Byte.class || boxed == Short.class || boxed == Float.class || boxed == Character.class)
            return byteShortFloatOrCharCodec(boxed);
        Codec<?> codec = registry.get(boxed);
        MongoValueCodec throughCodec = registryCodec(codec);
        // The values of most fields. The driver's own codec for each writes one BSON value, made here as it would be
        // written, without the writer and document a codec needs around it; a codec the application registered for the
        // class is asked as before.
        if (codec.getClass() == LongCodec.class)
            return plainCodec(BsonType.INT64, value -> new BsonInt64((Long) value), stored -> stored.asInt64().getValue(), throughCodec);
        if (codec.getClass() == IntegerCodec.class)
            return plainCodec(BsonType.INT32, value -> new BsonInt32((Integer) value), stored -> stored.asInt32().getValue(), throughCodec);
        if (codec.getClass() == BooleanCodec.class)
            return plainCodec(BsonType.BOOLEAN, value -> BsonBoolean.valueOf((Boolean) value), stored -> stored.asBoolean().getValue(), throughCodec);
        if (codec.getClass() == DoubleCodec.class)
            return plainCodec(BsonType.DOUBLE, value -> new BsonDouble((Double) value), stored -> stored.asDouble().getValue(), throughCodec);
        if (codec instanceof StringCodec strings && strings.getClass() == StringCodec.class && strings.getRepresentation() == BsonType.STRING)
            return plainCodec(BsonType.STRING, value -> new BsonString((String) value), stored -> stored.asString().getValue(), throughCodec);
        if (codec.getClass() == ByteArrayCodec.class)
            return plainCodec(BsonType.BINARY, value -> new BsonBinary((byte[]) value), stored -> stored.asBinary().getData(), throughCodec);
        return throughCodec;
    }

    /**
     * A value that is one BSON value of type {@code stored}, as the driver's own codec for its class writes it. A value
     * stored as another type, as an int32 read into a field that has become a long, is read by {@code throughCodec},
     * which converts it or refuses it as the driver does.
     */
    private static MongoValueCodec plainCodec(BsonType stored, Function<Object, BsonValue> toBson, Function<BsonValue, Object> fromBson,
                                              MongoValueCodec throughCodec) {
        return new MongoValueCodec() {
            @Override public BsonValue encode(Object value) { return value == null ? BsonNull.VALUE : toBson.apply(value); }

            @Override public Object decode(BsonValue value) {
                if (value == null || value.isNull()) return null;
                return value.getBsonType() == stored ? fromBson.apply(value) : throughCodec.decode(value);
            }
        };
    }

    private static MongoValueCodec collectionCodec(Class<?> rawType, MongoValueCodec elementCodec) {
        boolean bulk = CopyOnWriteArrayList.class.isAssignableFrom(rawType) || CopyOnWriteArraySet.class.isAssignableFrom(rawType);
        Supplier<Collection<Object>> newCollection = constructorOf(rawType);
        return new MongoValueCodec() {
            @Override public BsonValue encode(Object value) {
                if (value == null) return BsonNull.VALUE;
                Collection<?> elements = (Collection<?>) value;
                // Some concurrent queues walk the entire collection to count it.
                BsonArray array = elements instanceof CopyOnWriteArrayList<?> || elements instanceof CopyOnWriteArraySet<?>
                        || elements instanceof ConcurrentHashMap.KeySetView<?, ?> ? new BsonArray(elements.size()) : new BsonArray();
                for (Object element : elements) array.add(elementCodec.encode(element));
                return array;
            }

            @Override public Object decode(BsonValue value) {
                if (value == null || value.isNull()) return null;
                BsonArray array = value.asArray();
                Collection<Object> elements = bulk ? new ArrayList<>(array.size()) : newCollection.get();
                for (BsonValue element : array) elements.add(elementCodec.decode(element));
                if (!bulk) return elements;
                // One copy for the whole collection, including when the entity uses a subclass.
                var collection = newCollection.get();
                collection.addAll(elements);
                return collection;
            }
        };
    }

    private static MongoValueCodec mapCodec(Class<?> rawType, Type keyType, MongoValueCodec valueCodec) {
        if (keyType != String.class && keyType != Integer.class && keyType != Long.class)
            throw new IllegalArgumentException("Mongo map keys must be String, Integer or Long, not " + keyType);
        boolean concurrent = rawType == ConcurrentHashMap.class;
        Supplier<Map<Object, Object>> newMap = concurrent ? null : constructorOf(rawType);
        return new MongoValueCodec() {
            @Override public BsonValue encode(Object value) {
                if (value == null) return BsonNull.VALUE;
                Map<?, ?> map = (Map<?, ?>) value;
                BsonDocument document = map instanceof ConcurrentHashMap<?, ?>
                        ? new BsonDocument(capacity(map.size())) : new BsonDocument();
                for (Map.Entry<?, ?> entry : map.entrySet())
                    document.append(Objects.requireNonNull(entry.getKey(), "map key").toString(), valueCodec.encode(entry.getValue()));
                return document;
            }

            @Override public Object decode(BsonValue value) {
                if (value == null || value.isNull()) return null;
                BsonDocument document = value.asDocument();
                Map<Object, Object> map = concurrent ? new ConcurrentHashMap<>(document.size()) : newMap.get();
                for (Map.Entry<String, BsonValue> entry : document.entrySet()) {
                    String name = entry.getKey();
                    Object key = keyType == Integer.class ? Integer.valueOf(name) : keyType == Long.class ? Long.valueOf(name) : name;
                    // A custom map can accept null values, so put alone cannot identify a previous null.
                    if (!concurrent && keyType != String.class && map.containsKey(key))
                        throw new IllegalArgumentException("duplicate numeric map key " + key + " after converting '" + name + "'");
                    Object decoded = valueCodec.decode(entry.getValue());
                    if (concurrent && decoded == null)
                        throw new IllegalArgumentException("ConcurrentHashMap cannot store null for key " + name);
                    Object previous = map.put(key, decoded);
                    if (previous != null && keyType != String.class)
                        throw new IllegalArgumentException("duplicate numeric map key " + key + " after converting '" + name + "'");
                }
                return map;
            }
        };
    }

    /** Resolve the collection constructor once, when preparing the mapping. */
    @SuppressWarnings("unchecked")
    private static <T> Supplier<T> constructorOf(Class<?> type) {
        if (type.isInterface() || Modifier.isAbstract(type.getModifiers()))
            throw new IllegalArgumentException("initialize " + type.getName() + " with a concrete collection");
        try {
            Constructor<?> constructor = type.getConstructor();
            if (!constructor.canAccess(null)) throw new IllegalArgumentException("cannot access " + constructor);
            return () -> {
                try {
                    return (T) constructor.newInstance();
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("cannot create " + type.getName(), e);
                }
            };
        } catch (NoSuchMethodException e) {
            throw new IllegalArgumentException(type.getName() + " needs a public no-argument constructor", e);
        }
    }

    /** BSON has no byte, short, float or char: they are saved as int32, double and string. */
    private static MongoValueCodec byteShortFloatOrCharCodec(Class<?> type) {
        return new MongoValueCodec() {
            @Override public BsonValue encode(Object value) {
                if (value == null) return BsonNull.VALUE;
                if (type == Character.class) return new BsonString(value.toString());
                if (type == Float.class) return new BsonDouble(((Number) value).doubleValue());
                return new BsonInt32(((Number) value).intValue());
            }

            @Override public Object decode(BsonValue value) {
                if (value == null || value.isNull()) return null;
                if (type == Character.class) {
                    String text = value.asString().getValue();
                    if (text.length() != 1) throw new IllegalArgumentException("a char field needs one character, not \"" + text + "\"");
                    return text.charAt(0);
                }
                if (type == Float.class) return (float) value.asNumber().doubleValue();
                int number = value.isInt32() ? value.asInt32().getValue() : value.asNumber().decimal128Value().bigDecimalValue().intValueExact();
                if (type == Byte.class && number == (byte) number) return (byte) number;
                if (type == Short.class && number == (short) number) return (short) number;
                throw new IllegalArgumentException(number + " is out of range for " + type.getSimpleName());
            }
        };
    }

    /** A value written and read by a codec of the registry, which needs a writer or reader placed on a value of a document. */
    @SuppressWarnings("unchecked")
    private static MongoValueCodec registryCodec(Codec<?> ofRegistry) {
        Codec<Object> codec = (Codec<Object>) ofRegistry;
        return new MongoValueCodec() {
            @Override public BsonValue encode(Object value) {
                if (value == null) return BsonNull.VALUE;
                BsonDocument wrapper = new BsonDocument();
                try (BsonDocumentWriter writer = new BsonDocumentWriter(wrapper)) {
                    writer.writeStartDocument();
                    writer.writeName("v");
                    codec.encode(writer, value, EncoderContext.builder().build());
                    writer.writeEndDocument();
                }
                return wrapper.get("v");
            }

            @Override public Object decode(BsonValue value) {
                if (value == null || value.isNull()) return null;
                try (BsonDocumentReader reader = new BsonDocumentReader(new BsonDocument("v", value))) {
                    reader.readStartDocument();
                    reader.readBsonType();
                    reader.skipName();
                    Object decoded = codec.decode(reader, DecoderContext.builder().build());
                    reader.readEndDocument();
                    return decoded;
                }
            }
        };
    }
}
