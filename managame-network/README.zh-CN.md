[English](README.md) | 中文

# managame-network

通用游戏服务器网络组件，基于 Netty 4.2。目前提供 **TCP、WebSocket（ws）、安全 WebSocket（wss）** 服务端（另可做 TLS over TCP），供服务器内部使用的 **HTTP/1.1（含 HTTPS）** 服务，以及自动重连的 **TCP 客户端**。
连接统一抽象为 `Connection`，业务通过 `ConnectionHandler` 接收生命周期与消息；中间的 Netty 管线可以自由添加、复用、定制任意 `ChannelHandler`。

## 快速开始

分两步：`ConnectionInitializer` 描述每个连接的管线长什么样，`NetworkServer` 负责在某个端口上监听。

```java
// TCP：4 字节长度头分帧 + 自己的编解码
ConnectionInitializer tcp = ConnectionInitializer.tcp()
        .addLast(NetworkHandlers.lengthFieldFraming(1 << 20))
        .addLast("codec", MyCodec::new)
        .handler(gameHandler)
        .build();

// WebSocket：二进制帧，每条消息以 ByteBuf 交给后续 handler
ConnectionInitializer ws = ConnectionInitializer.ws("/game")
        .addLast("codec", MyCodec::new)
        .handler(gameHandler)
        .build();

// WSS：证书可来自 PEM（PKCS#8 私钥）或 PKCS#12/JKS
SslContext ssl = NetworkSsl.server(Path.of("server.p12"), "changeit".toCharArray());
ConnectionInitializer wss = ConnectionInitializer.wss("/game", ssl)
        .addLast("codec", MyCodec::new)
        .handler(gameHandler)
        .build();

// 监听：自带线程组（1 个 boss + Netty 默认数量的 worker，开启 TCP_NODELAY）
NetworkServer tcpServer = NetworkServer.start(9000, tcp);
NetworkServer wssServer = NetworkServer.start(new InetSocketAddress("0.0.0.0", 9443), wss);

// 关闭：幂等；关闭监听，不再接入新连接。已接入的连接归业务所有，见"线程与资源"
wssServer.close();
```

`ConnectionInitializer` 就是一个普通的 Netty `ChannelInitializer`，只保存配置，可以同时挂到多个端口，也可以直接交给业务自己的 `ServerBootstrap.childHandler(...)`，或者用 `EmbeddedChannel` 在不开 socket 的情况下测试。

端口传 0 时绑定随机端口，`server.port()` 返回实际端口；传 `InetSocketAddress` 可以指定监听网卡。

## 管线布局与 Handler 定制

每个连接的管线固定为以下顺序（名称见 `PipelineNames`）：

```
[metrics] | addFront… | ssl | http-codec, http-aggregator, ws-path, [ws-compression], ws-protocol, ws-aggregator,
ws-messages | flush | addLast… | customize | connection → ConnectionHandler
```

`metrics` 只出现在[上报指标](#指标)的监听器上。

`flush` 是 Netty 的 `FlushConsolidationHandler`。每次 `connection.write` 都会 flush，它把这些 flush 合并：一次读里的写，或者业务线程在 EventLoop 一轮里的写，用一次系统调用发出去。没有它时每条消息单独一次系统调用，实测 echo 吞吐只有有它时的四分之一到五分之一。需要每条单独 flush 时，用 `customize(p -> p.remove(PipelineNames.FLUSH))` 去掉它。

| 方式 | 位置 | 适用 |
| --- | --- | --- |
| `addFront(name, …)` | TLS / WebSocket 之前，看到原始字节 | IP 过滤、HAProxy 协议、流量整形、原始字节日志 |
| `addLast(name, …)` | TLS / WebSocket 之后，`connection` 之前 | 分帧、编解码、心跳/空闲检测、鉴权 |
| `customize(pipeline -> …)` | 所有 handler 装好之后、`connection` 之前 | 按 `PipelineNames` 在内置 handler 前后插入、替换、移除 |

同一段内按声明顺序排列。每个 handler 有两种传法：

- **共享实例**：`addLast("log", new LoggingHandler())`，必须标注 `@Sharable`，所有连接共用；传入非 `@Sharable` 实例会直接抛 `IllegalArgumentException`。
- **工厂**：`addLast("frame", () -> new LengthFieldBasedFrameDecoder(...))`，每个连接新建一个，用于有状态的 handler（解码器等）。

### 复用：HandlerChain

`HandlerChain` 是一组有序、具名、不可变的 handler 定义，可装到任意多个 `ConnectionInitializer`，也可以装进自己 bootstrap 的管线（例如测试客户端）：

```java
HandlerChain protocol = HandlerChain.builder()
        .addLast("decoder", MyDecoder::new)          // 每连接一个
        .addLast("encoder", MyEncoder.INSTANCE)      // @Sharable，共用
        .build();

ConnectionInitializer.tcp().addLast(NetworkHandlers.lengthFieldFraming(1 << 20)).addLast(protocol)...
ConnectionInitializer.ws("/game").addLast(protocol)...  // WebSocket 本身按消息分帧，无需长度头
protocol.addTo(clientChannel.pipeline());               // 客户端复用同一份定义
```

内置的可复用链（`NetworkHandlers`）：

- `lengthFieldFraming(maxFrameLength)` 使用 4 字节大端长度头，头中只写正文长度。接收上限包含长度头，最小为 4。要接收 1 MiB 正文，应设为 `(1 << 20) + 4`。发送时只补长度头，应用应在发送前检查对端的接收上限。两个 handler 名为 `frame-decoder` 和 `frame-encoder`。
- `readTimeout(Duration)` 在名为 `read-timeout` 的 handler 持续收不到输入时关闭连接。WebSocket 使用 `addFront` 时，原始流量包括 Ping 都能刷新超时。使用 `addLast` 时要求收到业务消息，Ping 已由前面的协议处理器应答。

同一个连接或 HTTP 初始化器的 `addFront` 和 `addLast` 共用一套 handler 名称，不能重名，也不能占用该管线的内置名称。
注册单个 handler 或整条 `HandlerChain` 时，只要有一项校验失败，整个操作就不会添加任何 handler 或占用名称。修正后可以在同一个 Builder 上重试。

## WebSocket

`WebSocketConfig` 配置路径与消息形式：

```java
WebSocketConfig config = WebSocketConfig.of("/game")
        .withMessages(WebSocketMessages.TEXT)   // BINARY（默认）/ TEXT / FRAMES
        .withMaxMessageSize(256 * 1024)          // 默认 1 MiB，超出以 1009 关闭
        .withSubprotocols("game.v1")
        .withCompression(true);                  // permessage-deflate
ConnectionInitializer.ws(config)...
```

- **BINARY / TEXT**：只接收对应类型的数据帧，payload 以 `ByteBuf` 交给 `addLast` 段，写出的 `ByteBuf` 自动包成对应帧，因此 TCP 与 WebSocket 可以共用同一套编解码 handler；收到另一种帧以 1003 关闭。
- **FRAMES**：不做转换，handler 直接收发 `WebSocketFrame`。
- 任何模式下写出的 `WebSocketFrame` 原样发送。
- 路径精确匹配（允许 query string），其它路径返回 404。握手请求（URI、headers、子协议）在 `onActive` 之前存入
  `connection.get(NetworkAttributes.WEBSOCKET_HANDSHAKE)`，可读取 token 或代理转发的真实 IP。
- 在握手阶段拒绝连接：`addLast` 一个处理 `HandshakeComplete` 用户事件的 handler，校验失败直接 `ctx.close()`，该连接不会触发 `onActive`。
- 建连完成靠 Netty 的用户事件（`SslHandshakeCompletionEvent`、`HandshakeComplete`）传到管线末端的 `connection` 来判断，所以自定义 handler 不处理的用户事件要 `ctx.fireUserEventTriggered(event)` 转发下去（`ChannelInboundHandlerAdapter` 默认就会转发），否则 `onActive` 不会触发。

## Channel 与 Connection 的映射

Connection 怎么创建、怎么获取，都由 `ConnectionMapper` 决定，框架自己不持有 Connection：

- `create(channel)`：每个 channel 建连完成时调用一次，返回值交给 `onActive`。可以新建，也可以返回已有对象（如断线重连时恢复会话）。抛异常或返回 null 时关闭连接，不触发 `onActive`。
- 后续回调（`onRead`、`onEvent`、`onException`、`onInActive`）都通过 `get(channel)` 取 Connection，映射可以随时改变。管线异常只查询一次映射，将结果交给 `onException`。没有映射时跳过回调，收到的消息仍会释放，遇到管线异常则关闭连接。
- `remove(channel)` 在 `onInActive` 之后立即调用。如果 `create` 保存映射后抛异常或返回 null，关闭前也会调用 `remove` 回滚映射，此时不触发上线和下线回调。移除后 `get` 应返回 null。

三个方法都在该 channel 的 EventLoop 上被调用。框架本身不保存任何连接状态，"是否已建连、是否已断开"都以 `get` 的结果为准：`create` 之前和 `remove` 之后取不到，就没有回调；此时发生的异常会直接关闭 channel。

默认实现 `ConnectionMapper.attribute()` 为每个 channel 新建一个 `NettyConnection`，存进 `NetworkAttributes.CONNECTION`（`onInActive` 之后清除），自定义的 Netty handler 可以通过 `ctx.channel().attr(NetworkAttributes.CONNECTION).get()` 取到。

自定义示例：用自己的会话类型、存在自己的表里：

```java
class GameSession extends NettyConnection {          // NettyConnection 可继承，channel() 可取底层 Channel
    long playerId;
    GameSession(Channel channel) { super(channel); }
}

class SessionTable implements ConnectionMapper {
    final Map<ChannelId, GameSession> sessions = new ConcurrentHashMap<>();
    public Connection create(Channel ch) { GameSession s = new GameSession(ch); sessions.put(ch.id(), s); return s; }
    public Connection get(Channel ch) { return sessions.get(ch.id()); }
    public void remove(Channel ch) { sessions.remove(ch.id()); }
}

ConnectionInitializer.tcp().connectionMapper(new SessionTable()).handler(gameHandler)...
```

也可以完全不用 `NettyConnection`，自己实现 `Connection` 接口。

## ConnectionHandler 语义

- 同一个 `ConnectionInitializer` 的所有连接共用同一个 `ConnectionHandler` 实例；连接级状态放在 `Connection` 的 attribute 或自己的 Connection 类型中。回调拿到的 Connection 就是 `ConnectionMapper` 当时返回的对象。
- 同一连接的回调都在该连接的 EventLoop 上按顺序执行，不能阻塞。
- `onActive`：TCP 接入、TLS 握手、WebSocket 握手（按配置）全部完成后调用，握手失败的连接不会出现在 `ConnectionHandler` 中。`handshakeTimeout`（默认 10 秒）设置的是 Netty 自带的 TLS 握手超时和 WebSocket 握手超时；后者从收到升级请求才开始计时，所以连上后什么都不发的客户端要靠 `NetworkHandlers.readTimeout(...)` 关闭，生产环境应当配置。
- `onRead`：消息在回调返回后被 release；需要异步保留的 `ByteBuf` 请先 `retain()`。
- `onInActive`：每个 `onActive` 过的连接最多一次；只有映射已不再返回 Connection 时才会跳过。
- `onEvent`：管线中的用户事件（如 `IdleStateEvent`），不含 TLS / WebSocket 握手事件。
- `onException`：连接存活期间的异常（包括其它回调抛出的异常）。连接不会自动关闭，由业务决定。连接关闭时还在等待的写入失败后不会走到这里，不管有多少条：`onInActive` 会告知连接已断开。
- `Connection.write` 返回 `ACCEPTED` / `INACTIVE` / `NOT_WRITABLE`（超过写缓冲高水位），不阻塞。被拒绝的消息仍归调用方，不再使用时由调用方释放。

跨线程写入时，在 EventLoop 上排队等待编码的消息也计入写水位。Netty 知道 `ByteBuf` 的大小。自定义消息应通过
`ServerBootstrap.childOption` 和 `Bootstrap.option` 设置 `ChannelOption.MESSAGE_SIZE_ESTIMATOR`，计入帧头和消息体编码后的大小，
其他消息交给 `DefaultMessageSizeEstimator.DEFAULT.newHandle()` 估算。否则大包在编码前可能只按一个小对象计算。高水位是背压信号，排队字节数仍可能超过它。

## HTTP 服务

面向服务器内部的 HTTP/1.1 服务，例如 GM 接口、支付回调、健康检查。和长连接一样分两步：`HttpInitializer` 描述管线，`NetworkServer` 负责监听。

```java
HttpInitializer admin = HttpInitializer.http()                // HTTPS：HttpInitializer.https(sslContext)
        .contextPath("/admin")                                 // 只处理 /admin 下的请求，其它路径直接 404
        .maxContentLength(256 * 1024)                          // 请求体上限，默认 1 MiB，超出返回 413 并关闭连接
        .addFront("ip", new RuleBasedIpFilter(...))            // 原始字节层：IP 白名单等
        .handler(exchange -> {
            if (exchange.path().equals("/gm/kick")) {          // 请求 /admin/gm/kick?id=1 时 path() 为 /gm/kick
                String body = exchange.request().content().toString(UTF_8);  // 请求在 handle 返回后释放，需要的数据先取出来
                gameExecutor.execute(() -> exchange.respond(json(OK, kick(body))));   // 可以在任意线程稍后应答
            } else {
                exchange.respond(HttpResponseStatus.NOT_FOUND);
            }
        })
        .build();
NetworkServer http = NetworkServer.start(8080, admin);
```

- `HttpHandler.handle(exchange)` 在连接的 EventLoop 上调用，不能阻塞。`HttpExchange` 代表一次请求和它的响应：
  - `request()`：聚合后的完整请求（`FullHttpRequest`），`handle` 返回后被释放，异步使用前要 `retain()` 或先取出数据；
  - `path()`：去掉 contextPath 和查询串后的路径，保持原始编码，例如 contextPath 为 `/admin` 时，`/admin/users?id=1` 得到 `/users`，`/admin` 本身得到 `/`；
  - `respond(...)` 可在任意线程应答，重复应答返回 false。响应带有 `Transfer-Encoding` 时移除 `Content-Length`，否则按内容长度补上缺失的 `Content-Length`（204/304 除外）。
    如果处理这些响应头时发生异常，服务端会释放原响应并发送空的 500 响应。这次应答仍算首次应答，异步应答也遵循同一规则。
  - `remoteAddress()`：对端地址。
- `contextPath` 默认为根路径；末尾的 `/` 会被忽略。不在其下的请求直接返回 404，不会进入 `HttpHandler`。`addLast` 段的 handler 不受它限制，能看到所有请求。
- 每个请求必须恰好应答一次；`handle` 抛异常时返回 500。
- 响应严格按请求顺序发出：一个请求读完后，连接暂停读取，直到它的最终响应写出（100 Continue 这类临时响应不算）。因此异步应答、客户端流水线发送多个请求都不会乱序。
- Netty 的 `HttpServerKeepAliveHandler` 处理 HTTP/1.1 和 HTTP/1.0 的连接复用。请求或响应带有 `Connection: close` 时，已经收到的后续流水线请求也不会交给处理器。
- `addLast` 段的 handler 看到的是 `FullHttpRequest`，可以自己直接应答（例如健康检查），但对自己消费掉的每个请求都必须写出一个最终响应，否则该连接不会再读取后续请求。
- HTTP/2 暂不支持：内部服务很少能从多路复用中获益，而 h2c 两种建连方式加上 TLS 的 ALPN 协商会让协议入口从一条变成三条。请求处理接口与协议无关，以后需要时可以加上，业务代码不用改。

管线布局见 `PipelineNames`：

```
addFront… | [ssl] | http-codec, http-flow, http-exchange, http-keep-alive, http-aggregator | addLast… | http-handler
```

### 限制异步应答的等待时间

异步处理期间，同一连接上的下一个请求需要等待。可以用应用自己的 `ScheduledExecutorService` 安排超时应答。
在处理器返回前取出需要的请求数据。迟到的应答由 `respond` 释放，超时不会取消已经开始的业务。

```java
HttpHandler admin = exchange -> {
    String path = exchange.path();
    var limit = scheduler.schedule(() -> exchange.respond(HttpResponseStatus.GATEWAY_TIMEOUT), 2, TimeUnit.SECONDS);
    workers.execute(() -> {
        try { exchange.respond(lookup(path)); }
        catch (RuntimeException e) { exchange.respond(HttpResponseStatus.INTERNAL_SERVER_ERROR); }
        finally { limit.cancel(false); }
    });
};
```

## 客户端

`NetworkClient` 维持到一个远端地址的连接：立即发起连接，之后连接失败或连接断开都会自动重连，每次基础等待时间翻倍，直到上限；连接稳定存活到上限时长后，才从下限重新开始，所以接受后立刻关闭的服务端（比如拒绝握手）被重连得越来越慢。每条连接做什么由传入的 handler 决定，通常就是一个 `ConnectionInitializer`，于是客户端连接和服务端连接用的是同一套 `ConnectionHandler` 语义：每次连上触发 `onActive`，断开触发 `onInActive`。

```java
ConnectionInitializer upstream = ConnectionInitializer.tcp()
        .addLast(NetworkHandlers.lengthFieldFraming(1 << 20))
        .addLast("codec", MyCodec::new)
        .handler(upstreamHandler)
        .build();
NetworkClient client = NetworkClient.connect(new InetSocketAddress("10.0.0.2", 7001), upstream);

client.isConnected();   // 当前连接是否可用
client.close();         // 停止重连并关闭当前连接
```

- 重连间隔默认 100 ms 到 10 秒，可用 `connect(bootstrap, address, minRetry, maxRetry)` 修改。为了错开重连，实际等待在翻倍的基础间隔上下随机浮动最多 20%，始终在上下限内。上下限相同时使用固定间隔。
- 传入自己的 `Bootstrap` 可以设置选项和线程组。和服务端一样，框架只在副本上补齐没设置的部分：没有线程组时自建 1 个 EventLoop（`close()` 时关闭），channel 类型按线程组选择，默认开启 `TCP_NODELAY`。同一个 bootstrap 可以用来建立多个客户端，例如到同一地址的多条连接。
- 客户端只为了关闭而保存当前的 channel，连接本身仍由 `ConnectionHandler` 交给业务。
- `ConnectionInitializer` 的 TLS 和 WebSocket 只实现了服务端一侧。TLS 或 WebSocket 客户端请传入自己的 `ChannelInitializer`（Netty 的客户端 `SslContext`、`WebSocketClientProtocolHandler` 等）。
- 每个客户端只选一次 EventLoop，建连和重试都用它。默认轮转调度下，共用线程组的客户端依次选取线程。
  `close()` 会取消排队的重试，关闭正在建立或已经建立的连接，保留应用传入的线程组。
  在客户端选定的 EventLoop 上调用 `close()` 会抛出 `IllegalStateException`，连接和重连状态保持不变。应用提供的共享线程组也遵循这条规则。

## 线程与资源

- 框架不记录已接入的连接，连接由业务自己保存和关闭（例如在 `onActive` 里登记、`onInActive` 里移除，关服时遍历自己的表调用 `connection.close()`）。
- 监听端口的所有设置（socket 选项、线程组、channel 类型）都用 Netty 自己的 `ServerBootstrap` API，框架不另行包装。`NetworkServer.start(bootstrap, address)` 只在副本上补齐业务没设置的部分，传入的 bootstrap 不会被修改，可以重复使用：

  | 业务没设置 | 框架补上 |
  | --- | --- |
  | 线程组 | 自建 1 个 boss 线程和 Netty 默认数量（CPU×2）的 worker 线程，`close()` 时一并关闭 |
  | channel 类型 | 按线程组选择：epoll 可用时用 epoll，否则 NIO |
  | `TCP_NODELAY` | `true` |

  ```java
  // 只改选项，线程组仍由框架创建和关闭
  NetworkServer server = NetworkServer.start(new ServerBootstrap()
          .option(ChannelOption.SO_BACKLOG, 1024)
          .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK, new WriteBufferWaterMark(32 * 1024, 64 * 1024))
          .childHandler(game), new InetSocketAddress(9001));

  // 多个端口（如 TCP + WS 同时对外）共享业务自己的线程组
  EventLoopGroup boss = NetworkTransports.newEventLoopGroup(1, "net-boss");
  EventLoopGroup worker = NetworkTransports.newEventLoopGroup(8, "net-worker");
  ServerBootstrap shared = new ServerBootstrap().group(boss, worker).option(ChannelOption.SO_BACKLOG, 1024);
  NetworkServer tcpServer = NetworkServer.start(shared.clone().childHandler(tcp), new InetSocketAddress(9000));
  NetworkServer wsServer = NetworkServer.start(shared.clone().childHandler(ws), new InetSocketAddress(9001));
  ```

  `NetworkServer.start(port, initializer)` 等同于用一个只设置了 child handler 的 bootstrap，所有设置都取默认值。
- 使用框架自建的线程组时，`close()` 会关闭仍在使用的连接，等待它们的 `onInActive` 执行完毕后返回。即使开始关服时工作线程正在执行任务，也遵守这个顺序。使用业务提供的线程组时，`server.close()` 只关闭监听端口，连接和线程组由业务关闭。
- `NetworkServer.start` 返回时已绑定完成。绑定失败会抛出 `NetworkException`。启动失败时，框架会关闭已创建的监听 Channel，只关闭自己创建的线程组。
- `start` 会阻塞。在应用提供的监听线程组或工作线程组内调用时，会在创建监听 Channel 和提交绑定任务之前抛出 `IllegalStateException`。
- 在监听端口的 EventLoop 或任一工作线程上调用 `close()` 会抛出 `IllegalStateException`，服务器状态保持不变。应用提供的线程组也遵守此约定。

## 当前范围

已实现：TCP / TLS over TCP / ws / wss 服务端，HTTP/1.1 / HTTPS 服务端，自动重连的 TCP 客户端。未包含：HTTP/2、TLS 与 WebSocket 客户端的现成封装、连接数与频率限制等，可通过 `addFront` / `addLast` 或自己的 `ChannelInitializer` 接入现成的 Netty handler 实现。

测试位于 `src/test/java/cn/managame/network`，使用真实回环连接覆盖回显、生命周期顺序、握手超时、路径 404、错误帧类型、超长消息、TLS 失败、handler 复用与校验、自定义 Connection 映射，并用 `EmbeddedChannel` 验证 `ConnectionInitializer` 可脱离 socket 使用；HTTP 测试用 JDK 自带的 `HttpClient` 和原始 socket 覆盖同步/异步应答、500、413、流水线顺序、前置 handler 自行应答和 HTTPS；客户端测试覆盖服务端晚启动、连接断开后的重连，以及关闭从未连上的客户端。

## 指标

监听器和 HTTP 指标会隔离后端抛出的运行时异常。每次绑定只记录首次异常，后续事件仍会尝试上报。
某个指标注册失败只会停用该指标。

给监听器传入 common 的 `Metrics` 和一个名字（作为 `listener` 标签）后，它就会上报指标；`HttpInitializer` 也有同样的设置。不属于某个监听器的 EventLoop 和直接内存，由应用绑定一次，后端采集之前没有任何开销：

```java
ConnectionInitializer game = ConnectionInitializer.ws("/game").handler(gameHandler).metrics(metrics, "game").build();
NetworkServer server = NetworkServer.start(9001, game);
Meter loops = NetworkMetrics.eventLoops(metrics, server.eventLoops(), "game");
Meter memory = NetworkMetrics.directMemory(metrics);
```

上报指标的监听器在管线最前面有一个 `metrics` handler，统计每次读和写。不上报的监听器没有这个 handler，每条消息没有额外开销。

| 指标 | 类型 | 回答的问题 |
| --- | --- | --- |
| `managame.network.connections.active` | gauge | 当前打开的 TCP 连接数 |
| `managame.network.connections.opened` | counter | 接受过的 TCP 连接数 |
| `managame.network.connections.busy` | counter | 连接超过高水位的次数，此时写入返回 `NOT_WRITABLE`：客户端读得太慢 |
| `managame.network.writes.refused` | counter | 每次 `NettyConnection.write` 被拒绝都计数，按 `status` 区分 `INACTIVE` 和 `NOT_WRITABLE` |
| `managame.network.bytes.read`、`managame.network.bytes.written` | counter | 线上的字节数，包含 TLS |
| `managame.network.handshakes.failed` | counter | 失败的 TLS 握手、超时的 WebSocket 握手 |
| `managame.network.exceptions` | counter | 打开的连接上发生的异常，带 `kind` 标签：`io`、`decode` 或 `other`（包含 handler 抛出的异常） |
| `managame.network.http.responses` | counter | 提交写出的最终响应数，包含 `addLast` 处理器和聚合器的应答，按 `status`（`2xx` 至 `5xx`）分类，排除 1xx 临时响应 |
| `managame.network.eventloop.pending_tasks` | gauge | 一组 EventLoop 里积压最多的那个的待执行任务数，带 `group` 标签：长时间大于零，说明线程跟不上 |
| `managame.network.memory.direct_used` | gauge | Netty 默认分配器使用的直接内存字节数 |

## 日志

经 `System.Logger` 输出，可以接任意日志实现，见工作区 README。

| Logger | 内容 |
| --- | --- |
| `cn.managame.network` | INFO：服务开始监听与停止，客户端连上与断开。DEBUG：每个连接的建立与关闭、每次连接失败、未建立就被关闭的连接。ERROR：`ConnectionMapper` 或 handler 出错。 |
| `cn.managame.network.http` | DEBUG：因错误关闭的 HTTP 连接。ERROR：`HttpHandler` 出错。 |

## 构建

`Metrics` 来自 managame-common；此外只依赖用到的 Netty 模块，不用 `netty-all`：common、buffer、transport、handler、codec-base、codec-http 和 epoll 的类，运行时
带 Linux x86-64 与 AArch64 的 epoll 原生库（其它平台用 NIO）。业务需要别的 Netty 模块时按同一版本自行加入，managame-bom 会
锁定这个版本。

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

测试会打开真实的回环连接，需要在沙箱外运行；`argLine` 给 JDK 的 Unix-domain selector 指定一个可写目录。
