package cn.managame.benchmark.data;

import cn.managame.benchmark.data.DataFixture.Player;
import cn.managame.benchmark.data.DataFixture.Players;
import cn.managame.data.GameData;
import java.time.Duration;
import java.util.List;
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
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;
import org.openjdk.jmh.infra.ThreadParams;

/** Each thread changes its own player while misses on unrelated ids start loads in the same repository. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Threads(4)
@Fork(1)
@Warmup(iterations = 3, time = 1)
@Measurement(iterations = 5, time = 1)
public class MixedLoadBenchmark {
    private GameData data;
    private Players players;

    @Setup public void start() {
        data = GameData.builder().errorHandler(failure -> {}).repositories(new DataFixture.DiscardingMapper(), List.of(Players.class))
                .flushInterval(Duration.ofHours(1)).cacheExpire(Duration.ofMillis(1)).build();
        players = data.repository(Players.class);
    }

    @TearDown public void stop() {
        var stats = data.stats().entities().getFirst().cache();
        data.close();
        if (stats.missRate() < 0.05) throw new AssertionError("too few cache misses: " + stats);
    }

    @State(Scope.Thread)
    public static class Keys {
        private Long player;
        private long firstCold;
        private int next;

        @Setup public void start(MixedLoadBenchmark bench, ThreadParams thread) {
            player = (long) thread.getThreadIndex() + 1;
            firstCold = player * 8192;
            bench.players.insert(new Player(player));
        }
    }

    /** A bounded ring of absent ids keeps the cold keys out of cache long enough to expire. */
    @Benchmark public boolean updateWithMisses(Keys keys) {
        int index = keys.next++;
        if ((index & 15) == 0) return players.get(keys.firstCold + ((index >>> 4) & 8191)) == null;
        return players.update(keys.player, player -> player.gold++);
    }
}
