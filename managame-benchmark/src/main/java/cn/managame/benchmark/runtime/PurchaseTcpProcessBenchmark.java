package cn.managame.benchmark.runtime;

/** PurchaseTcpBenchmark with the server in a separate JVM so client and server costs are measured separately. */
public class PurchaseTcpProcessBenchmark extends PurchaseTcpBenchmark {
    @Override protected boolean otherProcess() { return true; }
}
