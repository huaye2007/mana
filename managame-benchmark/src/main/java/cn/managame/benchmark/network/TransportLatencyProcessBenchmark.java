package cn.managame.benchmark.network;

/** Transport latency with the echo listener in a separate JVM. */
public class TransportLatencyProcessBenchmark extends TransportLatencyBenchmark {
    @Override protected boolean otherProcess() { return true; }
}
