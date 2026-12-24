package cn.managame.benchmark.network;

import cn.managame.benchmark.CountingSocketChannel;
import cn.managame.benchmark.PeerProcess;
import cn.managame.metrics.Metrics;
import cn.managame.network.netty.ConnectionInitializer;
import cn.managame.network.netty.NetworkHandlers;
import cn.managame.network.netty.NetworkServer;
import cn.managame.network.netty.NetworkSsl;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolConfig;
import io.netty.handler.codec.http.websocketx.WebSocketClientProtocolHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.TrustManagerFactory;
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
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/** One 64-byte message at a time, cycling through the connections. Handshakes finish during setup. */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Threads(1)
@Fork(1)
@Warmup(iterations = 2, time = 1)
@Measurement(iterations = 4, time = 1)
public class TransportLatencyBenchmark {
    public enum Transport { TCP, WS, TLS, WSS, TCP_256 }
    @Param public Transport transport;
    private static final String PASSWORD = "loopback";
    private final EventLoopGroup loops = CountingSocketChannel.newGroup("echo-client");
    private final List<Channel> channels = new ArrayList<>();
    private final ByteBuf payload = Unpooled.directBuffer(64).writeZero(64);
    private final Semaphore echoed = new Semaphore(0);
    private AutoCloseable server;
    private boolean websocket;
    private int next;

    protected boolean otherProcess() { return false; }

    @Setup public void start() throws Exception {
        websocket = transport == Transport.WS || transport == Transport.WSS;
        boolean secure = transport == Transport.TLS || transport == Transport.WSS;
        Path directory = secure ? Files.createTempDirectory("echo-tls-") : null;
        Path store = secure ? directory.resolve("localhost.p12") : null;
        try {
            SslContext ssl = secure ? certificate(store) : null;
            int port;
            if (otherProcess()) {
                PeerProcess peer = PeerProcess.start(TransportLatencyBenchmark.class,
                        List.of(Boolean.toString(websocket), secure ? store.toString() : "plain"));
                server = peer;
                port = peer.port();
            } else {
                NetworkServer listener = listen(websocket, store);
                server = listener;
                port = listener.port();
            }
            int count = transport == Transport.TCP_256 ? 256 : 1;
            CountDownLatch upgraded = new CountDownLatch(websocket ? count : 0);
            Bootstrap client = new Bootstrap().group(loops).channel(CountingSocketChannel.class)
                    .option(ChannelOption.TCP_NODELAY, true).handler(new ChannelInitializer<>() {
                @Override protected void initChannel(Channel channel) {
                    var pipeline = channel.pipeline();
                    if (ssl != null) pipeline.addLast(ssl.newHandler(channel.alloc(), "localhost", port));
                    if (websocket) {
                        var config = WebSocketClientProtocolConfig.newBuilder()
                                .webSocketUri((secure ? "wss" : "ws") + "://localhost:" + port + "/echo").build();
                        pipeline.addLast(new HttpClientCodec(), new HttpObjectAggregator(65536),
                                new WebSocketClientProtocolHandler(config));
                    } else {
                        NetworkHandlers.lengthFieldFraming(1024).addTo(pipeline);
                    }
                    pipeline.addLast(new SimpleChannelInboundHandler<>() {
                        @Override public void userEventTriggered(ChannelHandlerContext ctx, Object event) {
                            if (event == WebSocketClientProtocolHandler.ClientHandshakeStateEvent.HANDSHAKE_COMPLETE)
                                upgraded.countDown();
                            ctx.fireUserEventTriggered(event);
                        }
                        @Override protected void channelRead0(ChannelHandlerContext ctx, Object message) {
                            ByteBuf bytes = message instanceof BinaryWebSocketFrame frame ? frame.content() : (ByteBuf) message;
                            if (bytes.readableBytes() == 64) echoed.release();
                        }
                    });
                }
            });
            for (int i = 0; i < count; i++) channels.add(client.connect("127.0.0.1", port).sync().channel());
            if (!upgraded.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Upgrade timed out");
            for (int i = 0; i < count; i++) echo();
        } finally {
            if (secure) {
                Files.deleteIfExists(store);
                Files.deleteIfExists(directory);
            }
        }
    }

    @Benchmark public void echo() throws InterruptedException {
        Channel channel = channels.get(next);
        if (++next == channels.size()) next = 0;
        ByteBuf body = payload.retainedDuplicate();
        channel.writeAndFlush(websocket ? new BinaryWebSocketFrame(body) : body, channel.voidPromise());
        if (!echoed.tryAcquire(5, TimeUnit.SECONDS)) throw new IllegalStateException("Echo timed out");
    }

    @TearDown public void stop() throws Exception {
        channels.forEach(Channel::close);
        loops.shutdownGracefully(0, 5, TimeUnit.SECONDS).syncUninterruptibly();
        server.close();
        payload.release();
    }

    private static NetworkServer listen(boolean websocket, Path store) {
        var transport = websocket ? ConnectionInitializer.ws("/echo")
                : ConnectionInitializer.tcp().addLast(NetworkHandlers.lengthFieldFraming(1024));
        if (store != null) transport.ssl(NetworkSsl.server(store, PASSWORD.toCharArray()));
        return EchoFixture.startServer(transport, Metrics.noop());
    }

    /** Trust just this trial's localhost certificate. */
    private static SslContext certificate(Path store) throws Exception {
        Path keytool = Path.of(System.getProperty("java.home"), "bin", "keytool");
        if (!Files.exists(keytool)) keytool = Path.of(keytool + ".exe");
        Process process = new ProcessBuilder(keytool.toString(), "-genkeypair", "-alias", "localhost", "-keyalg", "EC",
                "-groupname", "secp256r1", "-dname", "CN=localhost", "-ext", "SAN=dns:localhost,ip:127.0.0.1",
                "-validity", "2", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", PASSWORD)
                .redirectErrorStream(true).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("keytool timed out");
        }
        if (process.exitValue() != 0) throw new IllegalStateException(new String(process.getInputStream().readAllBytes()));
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(KeyStore.getInstance(store.toFile(), PASSWORD.toCharArray()));
        return SslContextBuilder.forClient().trustManager(trust).build();
    }

    public static void main(String[] args) throws Exception {
        NetworkServer server = listen(Boolean.parseBoolean(args[0]), args[1].equals("plain") ? null : Path.of(args[1]));
        PeerProcess.serve(server, server.port());
    }
}
