package cn.managame.benchmark.data;

import cn.managame.benchmark.data.DataFixture.Item;
import cn.managame.benchmark.data.DataFixture.Items;
import cn.managame.benchmark.data.DataFixture.Player;
import cn.managame.benchmark.data.DataFixture.Players;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OperationsPerInvocation;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * Changes written per second by {@code flush()}, through a mapper that reads every field and keeps nothing: what a
 * round costs the framework itself (taking the changes, grouping them by operation, batching, putting back), apart
 * from any database. {@value #ROWS} changed players or items per round.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class WriteThroughputBenchmark {
    static final int ROWS = 1000;
    private final Player[] entities = new Player[ROWS];
    private final Item[] bag = new Item[ROWS];
    private final Item[] oneGroup = new Item[ROWS];
    private DataFixture fixture;
    private Items items;
    private Players players;

    @Setup(Level.Trial) public void start() {
        fixture = new DataFixture();
        players = fixture.players();
        for (int i = 0; i < ROWS; i++) {
            entities[i] = new Player(i + 1);
            players.insert(entities[i]);
        }
        items = fixture.items();
        for (int i = 0; i < ROWS; i++) {
            items.insert(bag[i] = new Item(i + 1, i, 0));
            items.insert(oneGroup[i] = new Item(ROWS + i + 1, 2 * ROWS, i));
        }
        fixture.data.flush();
    }

    @TearDown(Level.Trial) public void stop() { fixture.close(); }

    /** One player's replacements span two default batches. */
    @Benchmark @OperationsPerInvocation(ROWS) public void replaceInGroup() {
        for (Item item : oneGroup) {
            items.delete(item);
            item.slot += item.slot < ROWS ? ROWS : -ROWS;
            items.insert(item);
        }
        fixture.data.flush();
    }

    /** Transfers to another group using a new object and the original id. */
    @Benchmark @OperationsPerInvocation(ROWS) public void transfer() {
        for (int i = 0; i < ROWS; i++) {
            Item old = bag[i];
            items.delete(old);
            Item copy = new Item(old.uid, old.playerId == i ? i + ROWS : i, old.slot);
            copy.amount = old.amount;
            copy.configId = old.configId;
            items.insert(copy);
            bag[i] = copy;
        }
        fixture.data.flush();
    }

    @Benchmark @OperationsPerInvocation(ROWS) public void update() {
        for (Player player : entities) {
            player.gold++;
            players.update(player);
        }
        fixture.data.flush();
    }

    /** One type with deletes, replacements, inserts and updates in every round. */
    @Benchmark @OperationsPerInvocation(ROWS) public void mixed() {
        for (int i = 0; i < ROWS; i += 4) {
            Player old = entities[i];
            players.delete(old.id);
            players.delete(entities[i + 1].id);
            players.insert(entities[i + 1]);
            players.update(entities[i + 2]);
            long other = old.id <= ROWS ? old.id + ROWS : old.id - ROWS;
            players.insert(entities[i] = new Player(other));
        }
        fixture.data.flush();
    }
}
