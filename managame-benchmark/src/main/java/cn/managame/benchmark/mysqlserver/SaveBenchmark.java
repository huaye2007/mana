package cn.managame.benchmark.mysqlserver;

import cn.managame.benchmark.mysqlserver.MysqlServer.Bag;
import cn.managame.benchmark.mysqlserver.MysqlServer.Bags;
import cn.managame.benchmark.mysqlserver.MysqlServer.Item;
import cn.managame.benchmark.mysqlserver.MysqlServer.Items;
import cn.managame.benchmark.mysqlserver.MysqlServer.Player;
import cn.managame.benchmark.mysqlserver.MysqlServer.Players;
import java.sql.SQLException;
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
 * Rows a round writes per second into a real MySQL, {@value #ROWS} changed per {@code flush()}, which runs on the
 * calling thread: players of ten scalar columns, bags of one JSON column of {@value MysqlServer#BAG_ITEMS} entries,
 * items kept in groups of {@value #GROUP_SIZE}, and players inserted then deleted. The caller's CPU is the framework,
 * the driver and the encoding; the rest of the time is the server.
 */
@State(Scope.Thread)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Fork(1)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
public class SaveBenchmark {
    static final int ROWS = 1000, GROUP_SIZE = 20;
    private final Player[] players = new Player[ROWS];
    private final Bag[] bags = new Bag[ROWS];
    private final Item[] items = new Item[ROWS];
    private MysqlServer server;
    private Players playerRepository;
    private Bags bagRepository;
    private Items itemRepository;
    private long nextId = ROWS + 1;

    @Setup(Level.Trial) public void start() throws SQLException {
        server = new MysqlServer();
        playerRepository = server.data.repository(Players.class);
        bagRepository = server.data.repository(Bags.class);
        itemRepository = server.data.repository(Items.class);
        for (int i = 0; i < ROWS; i++) {
            playerRepository.insert(players[i] = new Player(i + 1));
            bagRepository.insert(bags[i] = new Bag(i + 1));
            itemRepository.insert(items[i] = new Item(i + 1, i / GROUP_SIZE, i % GROUP_SIZE));
        }
        server.data.flush();
    }

    @TearDown(Level.Trial) public void stop() { server.close(); }

    @Benchmark @OperationsPerInvocation(ROWS) public void update() {
        for (Player player : players) {
            player.gold++;
            playerRepository.update(player);
        }
        server.data.flush();
    }

    @Benchmark @OperationsPerInvocation(ROWS) public void updateJson() {
        for (Bag bag : bags) {
            bag.items.merge(5000, 1L, Long::sum);
            bagRepository.update(bag);
        }
        server.data.flush();
    }

    @Benchmark public void updateOneItem() { updateItems(1); }

    @Benchmark @OperationsPerInvocation(8) public void updateEightItems() { updateItems(8); }

    @Benchmark @OperationsPerInvocation(32) public void updateThirtyTwoItems() { updateItems(32); }

    @Benchmark @OperationsPerInvocation(33) public void updateThirtyThreeItems() { updateItems(33); }

    @Benchmark @OperationsPerInvocation(101) public void update101Items() { updateItems(101); }

    @Benchmark @OperationsPerInvocation(128) public void update128Items() { updateItems(128); }

    @Benchmark @OperationsPerInvocation(201) public void update201Items() { updateItems(201); }

    @Benchmark @OperationsPerInvocation(ROWS) public void updateItems() { updateItems(ROWS); }

    private void updateItems(int count) {
        for (int i = 0; i < count; i++) {
            Item item = items[i];
            item.amount++;
            itemRepository.update(item);
        }
        server.data.flush();
    }

    @Benchmark @OperationsPerInvocation(2 * ROWS) public void insertDelete() {
        long first = nextId;
        for (int i = 0; i < ROWS; i++) playerRepository.insert(new Player(nextId++));
        server.data.flush();
        for (long id = first; id < nextId; id++) playerRepository.delete(id);
        server.data.flush();
    }
}
