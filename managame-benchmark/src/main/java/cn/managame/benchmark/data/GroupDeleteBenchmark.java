package cn.managame.benchmark.data;

import cn.managame.benchmark.data.DataFixture.Item;
import cn.managame.benchmark.data.DataFixture.Items;
import cn.managame.data.GroupKeys;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Group;
import org.openjdk.jmh.annotations.GroupThreads;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/** Delete a loaded bag alone or alongside updates to another bag in the same change set segment. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.NANOSECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class GroupDeleteBenchmark {
    private final GroupKeys bag = GroupKeys.of(1L), neighbour = GroupKeys.of(65L);
    private DataFixture fixture;
    private Items items;

    @Setup public void start() {
        fixture = new DataFixture();
        items = fixture.items();
        items.insert(new Item(2000, 65, 0));
        fixture.data.flush();
    }

    /** Only the deleting thread refills the bag. Exclude that work from deletion latency. */
    @State(Scope.Thread)
    public static class Refill {
        @Setup(Level.Invocation) public void refill(GroupDeleteBenchmark state) {
            for (int i = 0; i < 1024; i++) state.items.insert(new Item(i + 1, 1, i));
            state.fixture.data.flush();
        }
    }

    @Benchmark public void alone(Refill refill) { items.deleteGroup(bag); }

    @Benchmark @Group("contended") @GroupThreads(1)
    public void delete(Refill refill) { items.deleteGroup(bag); }

    @Benchmark @Group("contended") @GroupThreads(1)
    public void update() {
        if (!items.update(neighbour, 0, item -> item.amount++)) throw new AssertionError();
    }

    @TearDown public void stop() { fixture.close(); }
}
