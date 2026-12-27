package cn.managame.benchmark.data;

import cn.managame.benchmark.data.DataFixture.Item;
import cn.managame.data.GameData;
import cn.managame.data.GroupKeys;
import cn.managame.data.GroupRepository;
import cn.managame.data.annotation.Preload;
import cn.managame.data.annotation.Repository;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/** Obtaining the view of 10,000 resident groups and flushing when no rows have changed. */
@State(Scope.Thread)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class PreloadBenchmark {
    @Repository
    @Preload
    public static final class AllItems extends GroupRepository<Integer, Item> {}

    private GameData data;
    private AllItems items;

    @Setup public void start() {
        data = GameData.builder().repositories(new DataFixture.DiscardingMapper(), List.of(AllItems.class))
                .errorHandler(failure -> {}).flushInterval(Duration.ofHours(1)).build();
        items = data.repository(AllItems.class);
        for (long id = 1; id <= 10_000; id++) items.insert(new Item(id, id, 0));
        data.flush();
    }

    @TearDown public void stop() { data.close(); }

    @Benchmark public Map<GroupKeys, Map<Integer, Item>> all() { return items.all(); }

    @Benchmark public void idleFlush() { data.flush(); }
}
