package cn.managame.example.data;

import cn.managame.data.mysql.JsonCodec;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.BeanProperty;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.KeyDeserializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.deser.ContextualDeserializer;
import com.fasterxml.jackson.databind.module.SimpleModule;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import java.io.IOException;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.function.Function;

/** 实体里集合、Map 这类字段和 JSON 列之间的转换，用 Jackson。线程安全：ObjectMapper 配好后可多线程共用。 */
public final class JacksonJsonCodec implements JsonCodec {
    private final ObjectMapper mapper = new ObjectMapper().enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .registerModule(new SimpleModule()
            .addKeyDeserializer(Integer.class, new NumericKey(Integer::valueOf))
            .addKeyDeserializer(Long.class, new NumericKey(Long::valueOf))
            .addSerializer(new ListSerializer())
            .addDeserializer(CopyOnWriteArrayList.class, new Bulk<>(CopyOnWriteArrayList::new, null))
            .addDeserializer(CopyOnWriteArraySet.class, new Bulk<>(CopyOnWriteArraySet::new, null)));

    /** 只接受写出时的十进制格式，避免 "1" 和 "01" 解码成同一个键。 */
    private static final class NumericKey extends KeyDeserializer {
        private final Function<String, Number> parse;

        NumericKey(Function<String, Number> parse) { this.parse = parse; }

        @Override public Object deserializeKey(String name, DeserializationContext context) {
            Number key = parse.apply(name);
            if (!name.equals(key.toString())) throw new IllegalArgumentException("非规范数字键 " + name);
            return key;
        }
    }

    /** 先读入局部列表，再一次性构造写时复制集合。 */
    private static final class Bulk<T> extends JsonDeserializer<T> implements ContextualDeserializer {
        private final Function<List<?>, T> create;
        private final JavaType bufferType;

        Bulk(Function<List<?>, T> create, JavaType bufferType) {
            this.create = create;
            this.bufferType = bufferType;
        }

        @Override public JsonDeserializer<?> createContextual(DeserializationContext context, BeanProperty property) {
            JavaType element = context.getContextualType().getContentType();
            return new Bulk<>(create, context.getTypeFactory().constructCollectionType(ArrayList.class, element));
        }

        @Override public T deserialize(JsonParser in, DeserializationContext context) throws IOException {
            return create.apply(context.readValue(in, bufferType));
        }
    }

    /** 使用迭代器的快照，避免读长度后业务线程清空列表导致下标越界。 */
    private static final class ListSerializer extends StdSerializer<CopyOnWriteArrayList<?>> {
        ListSerializer() { super(CopyOnWriteArrayList.class, false); }

        @Override public void serialize(CopyOnWriteArrayList<?> list, JsonGenerator out, SerializerProvider provider) throws IOException {
            out.writeStartArray(list);
            for (Object item : list) provider.defaultSerializeValue(item, out);
            out.writeEndArray();
        }
    }

    @Override public String encode(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Override public Object decode(String json, Type type) {
        try {
            return mapper.readValue(json, mapper.constructType(type));
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException(e);
        }
    }
}
