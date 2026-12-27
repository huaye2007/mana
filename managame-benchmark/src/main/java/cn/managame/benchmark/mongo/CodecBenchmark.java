package cn.managame.benchmark.mongo;

import cn.managame.data.annotation.Id;
import cn.managame.data.mongo.MongoEntityMapper;
import cn.managame.data.mongo.annotation.Collection;
import cn.managame.data.spi.EntityType;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoDatabase;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.bson.BsonDocument;
import org.bson.codecs.configuration.CodecRegistry;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.Warmup;

/** The mapper's BSON conversion alone, without a server or a change to the mapper's public API. */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
@Fork(1)
@State(Scope.Thread)
public class CodecBenchmark {
    @Collection(name = "titles")
    public static class Titles {
        @Id long id;
        List<String> values = new CopyOnWriteArrayList<>();
    }

    @Collection(name = "items")
    public static class Items {
        @Id long id;
        Map<Integer, Long> values = new ConcurrentHashMap<>();
    }

    @Collection(name = "badges")
    public static class Badges {
        @Id long id;
        Set<Long> values = ConcurrentHashMap.newKeySet();
    }

    @Param({"player", "map20", "map1000", "list20", "list1000", "keySet1000", "keySet10000"})
    public String shape;
    private MethodHandle encode, decode;
    private Object entity;
    private BsonDocument document;

    @Setup public void setup() throws Throwable {
        if (shape.equals("player")) entity = new MongoServer.Player(42);
        else if (shape.startsWith("list")) {
            Titles titles = new Titles();
            titles.id = 1;
            int count = Integer.parseInt(shape.substring(4));
            for (int i = 0; i < count; i++) titles.values.add("title" + i);
            entity = titles;
        } else if (shape.startsWith("keySet")) {
            Badges badges = new Badges();
            badges.id = 1;
            int count = Integer.parseInt(shape.substring(6));
            for (long i = 0; i < count; i++) badges.values.add(i);
            entity = badges;
        } else {
            Items items = new Items();
            items.id = 1;
            int count = Integer.parseInt(shape.substring(3));
            for (int i = 0; i < count; i++) items.values.put(5000 + i, (long) i);
            entity = items;
        }
        var mapperClass = MongoEntityMapper.class;
        var lookup = MethodHandles.privateLookupIn(mapperClass, MethodHandles.lookup());
        var constructor = lookup.findConstructor(mapperClass, MethodType.methodType(void.class, MongoDatabase.class, CodecRegistry.class));
        var mapper = (MongoEntityMapper) constructor.invokeExact((MongoDatabase) null, MongoClientSettings.getDefaultCodecRegistry());
        var type = EntityType.of(entity.getClass());
        mapper.prepare(type);
        encode = lookup.findVirtual(mapperClass, "encode", MethodType.methodType(BsonDocument.class, EntityType.class, Object.class))
                .bindTo(mapper).bindTo(type);
        decode = lookup.findVirtual(mapperClass, "decode", MethodType.methodType(Object.class, EntityType.class, BsonDocument.class))
                .bindTo(mapper).bindTo(type);
        document = encode();
        if (!document.equals((BsonDocument) encode.invokeExact(decode()))) throw new AssertionError(shape);
    }

    @Benchmark public BsonDocument encode() throws Throwable { return (BsonDocument) encode.invokeExact(entity); }

    @Benchmark public Object decode() throws Throwable { return (Object) decode.invokeExact(document); }
}
