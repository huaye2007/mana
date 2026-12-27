package cn.managame.benchmark.data;

import cn.managame.benchmark.data.DataFixture.Item;
import cn.managame.benchmark.data.DataFixture.Items;
import cn.managame.data.GroupKeys;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/** Same number of changed rows per flush, spread across different numbers of bags. */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class GroupWriteBenchmark {
    private static final int ROWS = 2048;
    @Param({"1", "8", "32"}) public int perGroup;
    private DataFixture fixture;
    private Items items;
    private GroupKeys[] keys;

    @Setup public void start() {
        fixture = new DataFixture();
        items = fixture.items();
        keys = new GroupKeys[ROWS / perGroup];
        for (int i = 0; i < keys.length; i++) {
            long owner = 10000L + i;
            keys[i] = GroupKeys.of(owner);
            for (int slot = 0; slot < perGroup; slot++) items.insert(new Item(10000L + i * perGroup + slot, owner, slot));
        }
        fixture.data.flush();
    }

    @Benchmark @OperationsPerInvocation(ROWS) public void update() {
        for (GroupKeys key : keys)
            for (int slot = 0; slot < perGroup; slot++)
                if (!items.update(key, slot, item -> item.amount++)) throw new AssertionError();
        fixture.data.flush();
    }

    @TearDown public void stop() { fixture.close(); }
}
