package cn.managame.benchmark.rpc;

/** The same calls with the responding worker and its node in a separate JVM. */
public class CallBurstProcessBenchmark extends CallBurstBenchmark {
    @Override protected boolean otherProcess() { return true; }
}
