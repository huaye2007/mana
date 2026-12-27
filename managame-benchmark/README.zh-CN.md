[English](README.md) | 中文

# managame-benchmark

为每个框架组件提供 JMH 基准测试，并为每个组件记录一份基线。这样一次改动让组件变快、变慢，或者内存分配变多，都能马上看出来。它是工具，不是组件：没有任何项目依赖它；测某个组件的基准只用这一个组件，不会把它和其他组件拼在一起测。

| 包 | 基准 | 测量内容 |
| --- | --- | --- |
| `cn.managame.benchmark.common` | `MetadataBenchmark`、`IdGeneratorBenchmark`、`MetricsBenchmark` | 构建 metadata、读取一个值、包装收到的字节、再设置一个值；生成 id；用 no-op 指标计数，与什么都不做对比；经 `Metrics` 用 LongAdder 计数，与直接用 LongAdder 对比，单线程和四线程（ns/op） |
| `cn.managame.benchmark.network` | `EchoThroughputBenchmark`、`EchoLatencyBenchmark`，以及对应的 `…ProcessBenchmark` | 在回环地址上回显带长度前缀的消息：多个消息在途时的每秒吞吐，以及单条消息的往返时间 |
| `cn.managame.benchmark.network` | `TransportLatencyBenchmark`、`TransportLatencyProcessBenchmark` | 64 字节消息在 TCP、TLS、二进制 WS、WSS 上的往返时间，以及 256 条 TCP 连接轮流收发的延迟 |
| `cn.managame.benchmark.runtime` | `ExecuteThroughputBenchmark`、`DispatchThroughputBenchmark`、`RouteLoadBenchmark` | 带和不带拦截器或指标的任务与请求吞吐、无应答消息分发、固定键和按消息成员路由、跨路由调用、续接、热键、新键、雪花 ID、满队列交接，以及任务和定时器延迟 |
| `cn.managame.benchmark.runtime` | `MixedLoadBenchmark` | 热键和阻塞任务混合时的往返延迟，以及开关排队计时的吞吐差异 |
| `cn.managame.benchmark.runtime` | `GameTimerBenchmark` | 定时器注册和取消吞吐，以及保留 10,240 或 1,048,576 个定时器时的游戏调时延迟 |
| `cn.managame.benchmark.runtime` | `StripedPurchaseBenchmark` | 通过 Dispatcher 在 4 或 8 个固定工作线程上执行内存购买逻辑，对比开启和关闭指标时的吞吐量 |
| `cn.managame.benchmark.runtime` | `WorkerPurchaseBenchmark` | 逐条分发内存购买请求，对比单线程、多个发送方共享玩家和按工作线程分配玩家时各工作线程的完成量 |
| `cn.managame.benchmark.runtime` | `PurchaseTcpBenchmark`、`PurchaseTcpProcessBenchmark` | 4 条本机回环 TCP 连接上的购买吞吐量和往返延迟，服务端与客户端同进程或分进程运行 |
| `cn.managame.benchmark.rpc` | `CallThroughputBenchmark`、`CallLatencyBenchmark`、`NotifyThroughputBenchmark`，以及对应的 `…ProcessBenchmark` | 多个请求在途时每秒应答的调用数和处理的通知数，以及单个调用的往返时间 |
| `cn.managame.benchmark.rpc` | `CallPressureBenchmark` | 比较连续键和低 10 位固定的键在四条连接上的吞吐，以及已有 0、3072、4095 个调用等待时 64 字节请求的往返延迟 |
| `cn.managame.benchmark.rpc` | `CallBurstBenchmark`、`CallBurstProcessBenchmark` | 在一条 TCP 连接上发送带追踪和身份元数据的 1 KiB 请求，工作线程异步应答，覆盖慢读取和集中超时 |
| `cn.managame.benchmark.ai` | `ToolInvokeBenchmark`、`SseParserBenchmark`、`AiHttpBenchmark`、`AiHttpProcessBenchmark` | 直接调用 `McpTools` 的开销（无参、显式参数、DTO record、带拦截器、带指标；ns/op）、W3C SSE 增量解析开销，以及回环 HTTP 下 `AiClient.call`、`AiClient.stream` 与 `McpHttpHandler`（`tools/call`）在单进程和双进程下的每秒吞吐 |
| `cn.managame.benchmark.data` | `RepositoryBenchmark`、`PreloadBenchmark`、`UpdateThroughputBenchmark`、`MixedLoadBenchmark`、`WriteThroughputBenchmark`、`GroupWriteBenchmark`、`GroupDeleteBenchmark`、`LogThroughputBenchmark` | 实体都在内存里时业务线程的开销（获取一万个常驻分组的实时视图，执行空闲轮次的 flush，读取玩家，复用或新建组键读取背包，构造单字段组键、复合组键和复合 Map 键，登记玩家或背包里一件物品的修改，实体在手里或在同一次调用里按 key 取出；ns/op），四个线程同时登记修改的每秒次数，四个线程各自更新一个玩家且每 16 次调用读取一个冷 id 时的每秒操作数，经一个什么都不保存的 Mapper 每秒写出的玩家更新数、混合操作数、每组修改 1、8 或 32 行的分组更新数、同组道具分批替换数和新建对象保留原 id 的跨组道具转移数，以及四个线程入队、经一个什么都不保存的 Writer 写出的每秒日志数：不含数据库的 managame-data 自身开销 |
| `cn.managame.benchmark.mysql` | `SaveThroughputBenchmark`、`BatchBenchmark` | 使用 MySQL 模式的内存 H2 数据库，测量实体更新、插入加删除、每次 1 行或 500 行的纯键实体更新，以及每批 500 条日志按天分表（同日不同时间戳）或按四个交替出现的 `VALUE` 值分表的写入速度 |
| `cn.managame.benchmark.mysqlserver` | `SaveBenchmark`、`LoadBenchmark` | 对真实 MySQL（`MANAGAME_DATA_MYSQL_URL`、`_USER`、`_PASSWORD`）：每秒写入的行数（标量列、JSON 列、每轮更新 1、8、32、33、101、128、201 或 1,000 个分组道具、插入加删除），以及 8 个线程每秒冷加载的实体数（按 id 或每组 20 个） |
| `cn.managame.benchmark.mongo` | `SaveBenchmark`、`LoadBenchmark`、`CodecBenchmark` | 前两项使用真实 MongoDB（`MANAGAME_DATA_MONGO_URI`）。用 `mongo --include=CodecBenchmark` 离线测量标量玩家、20 或 1,000 个元素的并发 Map 和写时复制列表，以及 1,000 或 10,000 个元素的 `newKeySet()` 的 BSON 编解码。 |

network 回显基准给传输层施加的负载和 rpc 基准相同，所以两者的差值就是 RPC 本身带来的开销。每个基准跑两种形态：两端都在同一个基准 JVM 里；以及对应的 `…ProcessBenchmark`，服务端在单独的进程里，见[两个进程](#两个进程)。

`executeAndCall` 和 `executeAndCallThen` 都测一次跨路由调用的三个任务，包括发起调用的任务。前者复用目标上下文，后者通过 `call(domain, key, task).then(onResult)` 创建目标上下文。
`executeAndCallWithFailureHandler` 测传入两个回调后正常返回的吞吐。`executeAndCallFailure` 测异常通过 `onFailure` 回到原路由的吞吐，复用预先创建的异常，排除构造异常栈和写日志的开销。四项都测开启和关闭指标时的吞吐。

`RouteLoadBenchmark` 除 `concurrentNewKeys` 外都用一个提交线程。`hotKey` 和 `snowflake` 每批执行 1,024 个相同计算量的任务，分别发往一个热键和同一生成器在同一时刻生成的不同 ID。两者各测两档计算量（`Blackhole.consumeCPU` 的参数为 512 和 8,192）。任务极短时，唤醒更多线程的开销可能超过并行执行带来的收益。

`newKeys` 每次都创建新上下文、使用新键，虚拟线程队列的空闲超时为 50 ms。`concurrentNewKeys` 用 4 个线程同时向同一个 domain 提交不同的新键。`handOnFull` 卡住正在执行的任务，让一个等待任务占满队列，再交接 1,024 个任务。这五项统计每秒任务数。`roundTrip` 测单个任务从提交到唤醒调用方的时间，`timerBurst` 测 1,024 个立即到期的定时器整批执行完成的时间，包含时间轮的 tick，均以微秒采样。吞吐基准的 Metered 版本也会为带拦截器的 runtime 开启计数器。旧版 `ExecuteThroughputMeteredBenchmark.executeIntercepted` 漏开了这些计数器。

`RouteLoadBenchmark.overloadRecovery` 用微秒测量一次完整的过载恢复过程。先让一个阻塞任务和一个等待交接的任务占满路由，确认下一次普通请求因过载被拒绝。随后释放阻塞任务，等待交接任务执行，再按正常准入规则提交新请求，直到新请求唤醒调用方。

`MixedLoadBenchmark` 把一半请求发给 1,000 个玩家中的 10 个。`roundTrip` 使用 32 个提交线程，每个线程等待当前请求完成后再发下一个。每个任务独立地以 5% 的概率休眠 10 ms，其余执行 `Blackhole.consumeCPU(512)`。JMH 输出的 P99 和 P99.9 包括排队、执行和唤醒调用方的时间。`queueTiming` 保留相同的键分布，改用 4 个线程各自提交并等待一批 1,000 个空任务，统计每秒任务数。两项都对比两种内置执行器关闭和开启 `slowQueue` 的表现。开启时阈值设为 10 秒，以单独观察计时开销。

`GameTimerBenchmark.scheduleAndCancel` 每次设置一个延迟一小时的任务并立即取消，统计每秒完成的次数。`advance` 预先设置 10,240 或 1,048,576 个一年后到期的任务，分别测试只靠调时推进的固定时钟和正常走时的时钟。每次操作增加一个一分钟后到期的任务，将游戏时间拨快一分钟，等任务在所属路由上执行。结果以毫秒计，包含时间轮走格、重排和任务投递，不包含初始定时器的创建和时间轮关闭。

runtime 的 Metered 基准测量任务执行期间更新指标的开销。`CountingMetrics` 不主动采集指标。固定线程执行器在采集时才汇总各工作线程的队列读取位置，虚拟线程在任务结束时累加一次域计数器。

`PendingMetricsBenchmark` 单独测量采集成本。虚拟线程执行器保留 10,240 或 1,048,576 个空闲键，每次操作读取总积压和最大积压，单位为微秒。`gauges` 读取注册给监控后端的两个指标，可以共享一次扫描。`direct` 直接向执行器查询两次实时值。创建键、等待初始任务完成和关闭执行器均不计入耗时。

`StripedPurchaseBenchmark` 分别用 4 和 8 个工作线程处理请求。固定用 4 个发送线程向同一批 1,024 名玩家分发请求，每个发送线程独立限制最多 1,024 个未应答请求。
处理器检查余额、扣款、增加物品并返回持有数量。每轮结束时等全部应答返回，检查应答、余额和物品总数。测试不包含网络和数据库 I/O。

`WorkerPurchaseBenchmark` 对同一个商店逐笔分发，每个发送线程最多保留 1,024 个未应答请求，窗口满时按工作线程读取应答数。
`single` 用 1 个发送线程和 1 个工作线程。`mixed` 用 4 个发送线程和 4 个工作线程，每个发送线程都访问全部 1,024 名玩家。
`partitioned` 在初始化时为每名玩家运行一次任务，确定其工作线程，再让每个发送线程只访问对应工作线程上的玩家，用于衡量发送方分布的影响。
JMH 汇总显示总吞吐。每轮另外输出每个工作线程每秒的成功应答数，计时包含等待未完成任务结束的时间，并核对任务数、应答数、余额和物品数量。

`PurchaseTcpBenchmark` 通过 TCP 执行同一套购买逻辑，每条连接负责互不重叠的 256 名玩家。
`purchase` 允许每条连接最多有 256 个未应答请求。`roundTrip` 每次等应答到达再发下一条，以微秒采样往返时间。
客户端核对成功码、每名玩家的应答顺序和物品持有数量。`PurchaseTcpProcessBenchmark` 将服务端放在独立进程，分开统计两端的 CPU 和内存分配。
两项都包含组帧、分发和应答送达，不访问数据库。

AI 的 HTTP 基准包含 128 KiB 的 JSON 响应和同等大小的强类型 SSE 事件。单进程和双进程测试都覆盖虚拟线程解码。

用 `--include=TransportLatency` 比较传输方式。握手在采样前完成。TLS 测试用 JDK 的 `keytool` 生成临时证书，客户端只信任本次证书。
`TCP_256` 每次只发送一条消息，轮流使用 256 条连接，模拟大部分连接空闲时的负载。

`CallLatency` 和 `CallPressure.roundTrip` 的单调用线程复用同一个回调和信号量。
分配量包含调用线程等待应答的开销，跨版本比较时请使用同一份基准代码。
`CallPressureBenchmark.rejectedBurst` 在对端等待表满时连发 256 次调用，计时到最后一次回调结束。每次回调都必须收到 `RPC_OVERLOADED`。

用 `--include=CallBurst` 测试异步应答。`callers16` 和 `callers32` 测量并发下单次调用的延迟，应答为 64 字节。
其他方法每次采样包含整批调用，直到所有回调结束。`largeReplies` 连发 128 个请求，每次应答 64 KiB，合计 8 MiB。
`slowReader` 在此基础上暂停调用端读取，提交完再等 10 ms 恢复。`timeouts` 连发 1024 个超时为 40 ms 的请求，接收端不应答。
`mixedReplies` 在同一条连接的八个 64 KiB 应答后安排一个 64 字节应答，统计整批九次调用的耗时。
应答码或长度错误、回调缺失都会使测试失败。

`GroupDeleteBenchmark` 测量删除已加载的 1,024 个道具所需的时间。`alone` 单独删除，`contended` 同时更新同一分段内的另一个背包。
比较 JMH 分别列出的 `delete` 和 `update` 的延迟分位数。补充道具和刷盘在删除计时之外，仍会影响并发更新和分配统计。

## 运行

先安装各组件，再把基准打成一个 jar：

```bash
cd managame-benchmark && mvn -o clean package
```

在本目录下按组件名运行，或者用 `all` 运行全部：

```bash
java -Djdk.net.unixdomain.tmpdir=D:\tmp -jar target/benchmarks.jar rpc
```

| 参数 | 含义 |
| --- | --- |
| `common`、`network`、`runtime`、`rpc`、`ai`、`data`、`mysql`、`mysqlserver`、`mongo`、`all` | 要运行的组件（`mysql` 是跑在 H2 上的 managame-data-mysql；`mysqlserver` 和 `mongo` 需要真实服务器，`all` 不包含它们） |
| `--save` | 把本次结果记录为新的基线 |
| `--include=<regex>` | 只运行名字匹配的基准，比如 `--include=CallLatency` |
| `--threshold=<percent>` | 结果变化超过多少才算变好或变差，默认 10 |
| `--results=<dir>` | 基线文件所在目录，默认 `results` |
| `--against=<jar>` | 不和基线比，而是和另一个版本的基准 jar 交替运行并比较，见[与改动前的代码对比](#与改动前的代码对比) |

`jdk.net.unixdomain.tmpdir` 会传给运行基准的 JVM。在 Windows 上，JDK 的 selector 需要用它指定一个可写目录。每个基准 JVM 都使用 1 GiB 堆，并关闭 Netty 的泄漏检测。跑完一个组件需要一到四分钟，用 `--against` 时是四倍。

### 只用较快的核

笔记本处理器有快慢两种核，Windows 会把程序在两种核之间挪动：基准一旦落到能效核上，所有结果会减半，持续几分钟，而代码一行没变。所以在核有快慢之分的机器上，Bench 只用最快的那些核，启动时会说明：

```
Kept to the 8 CPUs of the machine's faster cores, of its 18: on the slower ones every result halves
```

具体做法有两步：

- Bench 把自己限制在这些核上。它启动的每个进程都会继承这个限制，包括基准 JVM、对端进程和 `--against` 的另一个 jar。
- Bench 告诉每个 JVM 这些核一共是几个处理器（`-XX:ActiveProcessorCount`）。受限的 JVM 仍可能按整台机器的 CPU 数来计算（在 Windows 11 上的 Java 25 就观察到了这种情况），然后按这个数字安排 GC 线程、虚拟线程调度器和 Netty 的 EventLoop。

这样得到的是这么多个 CPU 上的结果，基线第一行会写明（`the 8 faster of 18 CPUs`）。结果不再取决于系统把这次运行放在哪些核上，但和用全部 CPU 跑出来的数字不同。各个核一样快的机器不做任何限制。目前只在 Windows 上区分快慢核，其它系统都当作各核相同。

## 基线

`results/<component>.csv` 第一行写明记录时的机器和日期，之后每行对应一个基准的一组参数。除了得分，每次运行还会用 JMH 的 GC profiler 和本项目的 `CostProfiler`，在基准 JVM 里围绕每一轮迭代测量开销：

| 列 | 含义 |
| --- | --- |
| `benchmark`、`params`、`mode` | 哪个基准、哪组参数、怎样测量（`thrpt`、`avgt`、`sample`） |
| `score`、`error`、`unit` | 结果，及其 99.9% 置信误差 |
| `alloc_bytes_per_op`、`alloc_mb_per_s` | 每次操作、每秒在堆上分配的字节数 |
| `p50`、`p99` | 采样延迟的中位数和第 99 百分位 |
| `gc_count`、`gc_ms` | 测量期间的 GC 次数和耗时 |
| `cpu_ns_per_op` | 整个基准 JVM 每次操作消耗的 CPU 时间 |
| `cpu_caller_ns_per_op` | 其中花在基准自己的线程（调用组件的线程）上的部分 |
| `cpu_eventloop_ns_per_op` | 花在 Netty 线程上的部分：连接两端的 EventLoop |
| `cpu_other_ns_per_op` | 花在其他 Java 线程上的部分：定时器、执行器、虚拟线程的载体线程 |
| `cpu_jvm_ns_per_op` | 花在 JVM 自身工作上的部分：GC 和 JIT 编译 |
| `direct_mib` | 迭代结束时 Netty 占用的直接内存，取各轮中的最大值 |
| `sent_bytes_per_op`、`received_bytes_per_op` | 每次操作在线上收发的字节数，不含 TCP/IP 头，由主动连接一方的 `CountingSocketChannel` 统计 |
| `busy_percent` | 其他程序占用了机器多少 CPU，取各轮中的最大值：在每轮迭代的开始和结束各读一次所有进程的 CPU 时间，基准 JVM 和它的对端进程不算在内 |
| `peer_cpu_ns_per_op`、`peer_cpu_eventloop_ns_per_op`、`peer_cpu_other_ns_per_op`、`peer_cpu_jvm_ns_per_op` | `…ProcessBenchmark` 中服务端进程每次操作的 CPU 时间，拆分方式同上 |
| `peer_alloc_bytes_per_op`、`peer_gc_count`、`peer_gc_ms`、`peer_direct_mib` | 服务端进程每次操作的堆分配、GC 次数和耗时、直接内存 |

线程结束后就读不到它的 CPU 时间了，而 JMH 会在最后一轮迭代取数之前就关闭基准的 fixture，连同其中的 EventLoop。所以 profiler 每 50 毫秒采样一次所有线程，已结束的线程按最后一次读数计算。

每次运行都会把各项结果和基线并排打印出来，第二行是开销；带宽等于每次操作的字节数乘以每秒操作数：

```
== rpc: against the baseline 2026-11-15 on Windows 11 amd64, the 8 faster of 18 CPUs, Java 25.0.3
CallThroughputBenchmark.call   connections=1 payload=64 window=1024   612,000 -> 598,000 ops/s  -2.3% same  alloc 1,010 B/op
    cpu 4,210 -> 4,305 ns/op (caller 610, eventloop 3,400, other 25, jvm 270)  |  gc 41 in 52 ms  |  direct 16.0 MiB  |  net 100+79 -> 100+79 B/op, 107.0 MB/s  |  busy 4%
```

判定规则：
- 结果的变化同时超过阈值和两次误差之和，才标为 `better` 或 `WORSE`，否则标为 `same`。
- 分配量的变化同时超过阈值和 32 字节，线上字节数的变化同时超过阈值和 4 字节，才会被标出。这两项不受机器状态影响，所以 `MORE ALLOCATION` 和 `MORE BYTES` 都算变差。
- 每次操作的 CPU 时间只显示、不参与判定，因为被调度到较慢的核上时它也会升高。
- 其他程序占用超过机器十分之一的 CPU 时，得分会被拖慢：这时变差的得分标为 `unsure (machine N% busy)`，`--save` 也不会保存这个组件的结果。占用量是从各个进程直接读出来的，系统服务也算在内；不用"整机负载减去基准自己的占用"来推算，因为这个差值在没有别的程序运行时也会显示占用了十分之一以上。
- 有任何一项变差，退出码为 1；没有变差但有 `unsure` 时为 3；否则为 0。

## 两个进程

游戏服务器之间是进程间通信，每个进程有自己的 JVM、GC 和线程。`…ProcessBenchmark` 把服务端（回显服务器或 world 节点）放进单独的进程：`PeerProcess` 用同一个 jar 和基准 JVM 相同的 JVM 参数启动它，基准 JVM 自己作为客户端（game 节点）。每轮迭代前后，对端进程测量自己的消耗，结果中两端分开显示：

```
CallThroughputProcessBenchmark.call   connections=1 payload=64 window=1024   598,000 ops/s  new  alloc 610 B/op
    client cpu 2,450 ns/op (caller 610, eventloop 1,600, other 40, jvm 200)  |  gc 4 in 15 ms  |  direct 3.4 MiB  |  net 100+79 B/op, 107.0 MB/s  |  busy 4%
    server cpu 1,700 ns/op (eventloop 1,550, other 0, jvm 150)  |  alloc 400 B/op  |  gc 2 in 8 ms  |  direct 2.0 MiB
```

两个进程仍然共享这台机器的 CPU。在单独进程里的 world 节点无法像进程内那样直接释放客户端的窗口，所以对于通知：它每处理 64 个就回一个通知，并在每轮迭代结束时，通过一次调用回报还没确认的数量。服务端的分配量变化也会标为 `SERVER ALLOCATION`，规则和客户端相同。

## 与改动前的代码对比

基线是在另一个时间点记录的，而机器此刻的状态未必和当时一样：笔记本发热、用电池供电或者换了电源模式时，所有程序都会变慢，而代码一行没变。另外，如果一个基准的线程要共用它被限制在的那几个核，它的结果在两次运行之间本来就会有百分之几的波动。每次操作的分配量不随机器变化，所以"结果变差、分配量没变"正是需要核实的情况。

`--against` 用来区分是机器的原因还是代码的原因。先用改动前的代码构建一个基准 jar，放在 `target/` 之外，再用当前版本和它对比：

```bash
git stash                                          # 回到改动前的代码
cd ../managame-rpc && mvn -o install -DskipTests
cd ../managame-benchmark && mvn -o clean package && cp target/benchmarks.jar D:/tmp/before.jar
git stash pop                                      # 恢复改动
cd ../managame-rpc && mvn -o install -DskipTests
cd ../managame-benchmark && mvn -o clean package
java -Djdk.net.unixdomain.tmpdir=D:\tmp -jar target/benchmarks.jar rpc --against=D:\tmp\before.jar
```

两个 jar 交替运行，对方先跑，各跑两次，这样两者面对的是同一时段里的机器，用的是同样的核，被告知的处理器数也相同。对方 jar 的输出写进一个临时目录下的日志文件，运行结束时会打印这个目录。如果对方 jar 没有保存任何结果（比如它认为机器太忙），运行会停下来并指出它的日志文件。

```
== rpc: against D:\tmp\before.jar, each run 2 times in turn, it first
CallThroughputBenchmark.call   connections=1 payload=64 window=1024   629,824/627,016 -> 621,989/618,503 ops/s  -1.3% same (it moved 0.4% itself)  alloc 1,010 -> 1,010 B/op
NotifyThroughputBenchmark.notifyPeer   connections=1 payload=64 window=1024   774,468/378,191 -> 798,003/791,224 ops/s  +38.0% unsure (it moved 69.0% itself)  alloc 404 -> 405 B/op
```

判定规则：
- 同时满足以下三条，才标为 `better` 或 `WORSE`：变化超过阈值；当前版本的两次结果都落在对方两次结果的同一侧；两者均值之差大于对方自己两次运行之间的波动。
- 变化超过阈值、但没有这么明确的，标为 `unsure`，意思是机器本身的波动和结果的变化一样大。
- 分配量的判定和基线模式相同。
- 这个模式不保存任何结果。有变差时退出码为 1；没有变差但有 `unsure` 时为 3；否则为 0。

出现 `unsure` 时，请关掉让机器忙碌的程序，或者把电源模式切到"最佳性能"，然后重跑。

## 工作流程

1. 改组件之前，先跑一次它的基准，了解它在你机器上的表现。
2. 改完再跑一次，看对比结果。如果某项变差了、但分配量没变，可能是机器的原因：先用 `--against` 核实，再去代码里找原因。核实后确实变差，就说明这次改动值得仔细检查。可以用 `-prof gc`，或者通过 JMH 自己的主类挂 profiler 来分析：`java -cp target/benchmarks.jar org.openjdk.jmh.Main <regex> -prof stack`。
3. 如果改动是有意让组件变快或变慢，或者新增了基准，就用 `--save` 保存新基线，并把 `results/` 和改动一起提交。这样这些文件的历史就是组件性能的历史。

数字只在同一台机器上才可比。这里的基线是在第一行写明的那台机器上记录的。在别的机器上，请用那台机器上的多次运行互相比较，不要拿来和这里的基线比。测量时请关掉其他重负载的程序；机器繁忙时跑出的结果不要保存为基线。

## 新增基准

- 放在它所测组件对应的包里，只使用这个组件（以及它依赖的下层组件）。
- 使用 `@Fork(1)`、`@Warmup(iterations = 3, time = 2)`、`@Measurement(iterations = 5, time = 2)`；纳秒级的基准每轮用 1 秒。这样每个组件只需几分钟，而不是几小时。
- 不需要测量的准备工作放在 `@Setup` 里：payload 用同一个 buffer 的副本，context 只构建一次。
- 测异步操作时，用一个窗口（由完成回调释放的 `Semaphore`）限制在途数量，并在 `@TearDown(Level.Iteration)` 里等本轮全部完成。调用失败就让基准失败，免得一条坏掉的路径因为"跑得快"而被当成正常。
- 走网络的基准，主动连接一方要使用 `CountingSocketChannel`（在 `CountingSocketChannel.newGroup` 创建的 group 上设置 `channel(CountingSocketChannel.class)`），这样才能统计线上字节数。
- 有服务端的基准，也要能把服务端放到单独进程里跑：fixture 在需要时用 `PeerProcess.start(<主类>)` 启动服务端；这个主类的 `main` 启动服务端后调用 `PeerProcess.serve`；再写一个 `…ProcessBenchmark` 子类，覆盖 `otherProcess()` 打开这个形态。
- 用 `--save` 运行一次，把新的基线行一起提交。

## 构建

```bash
mvn -o clean package
```

请先安装 managame-common、managame-network、managame-runtime、managame-rpc、managame-ai、managame-data、managame-data-mysql 和
managame-data-mongo。`mysqlserver` 和 `mongo` 基准会在环境变量指定的服务器里重新建表或建库：请给一个可以丢弃的库。
两项基准都由 Mapper 为分组道具创建默认的 `player_id` 普通索引。服务器和基准在同一台机器上时，机器忙碌度总会超过
Bench 允许保存基线的上限，所以它们的结果要手工对比，或用 `--against`。
