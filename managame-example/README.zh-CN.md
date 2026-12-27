[English](README.md) | 中文

# managame-example

基于纯 Spring（`spring-context`）将 `managame-network`、`managame-runtime`、`managame-rpc`、`managame-ai` 与 `managame-data-mysql` 装配在一起的游戏服务器参考示例。

## 进程入口

- [WorldServerApp](src/main/java/cn/managame/example/WorldServerApp.java)：纯净世界服进程，只装配 `WORLD` 域、`RpcNode` 与 `WorldHandle`，不引入客户端网关或玩家数据库。
  ```
  -Drpc.node=1 -Drpc.port=7101
  ```
- [GameServerApp](src/main/java/cn/managame/example/GameServerApp.java)：游戏服进程，显式装配 `DataConfig`（`UserRepository`、`PlayerAiStateRepository`、`AiAuditLogRepository`）、`GameServerConfig`、`RpcConfig`、`AiConfig`（绑定 `AiDispatcher` 与 `X-Game-Server-Id` 的单一 `AiClient`、绑定 `McpToolExecutor` 且支持 NPC/GM 独立 Token 热轮换与编译期 `@McpTool(routeKey = ...)` 路由及审计落盘的 `/mcp` 端点）以及登录/世界/AI 业务（`NpcAiService`：持久化对话代号与每日额度、玩家断线自动取消在途 SSE 流、删号双端清理、跨分片敏感词过滤、一键脚本降级开关）。通过 `SmartLifecycle` 与 `@DependsOn` 严格保障启停顺序（`McpEndpoint.stop -> NetworkServer / RpcNode -> AiClient / McpTools -> GameRuntime -> GameData -> DataSource`）。
  ```
  -Drpc.node=2 -Drpc.peers=1=127.0.0.1:7101 -Dgame.port=7001 -Dai.mcp.port=8082 -Dai.service.url=http://127.0.0.1:8081/api/ai -Dmysql.user=root -Dmysql.password=...
  ```
- [ClientMain](src/main/java/cn/managame/example/client/ClientMain.java)：示例 TCP 客户端，连接游戏服完成登录并经跨服 RPC 进入世界。

仓库类使用 `cn.managame.data.annotation.Repository` 供应用识别。`DataConfig` 显式注册这三个类，
通过 `@Bean` 把 GameData 创建的实例交给 Spring，避免 Spring 再创建一份。

网关和客户端都把 Netty 的 `MESSAGE_SIZE_ESTIMATOR` 设为 `GamePacketCodec.SIZES`。跨线程提交的包在等待编码时，4 字节长度、12 字节包头和 protobuf 消息体的序列化大小就已计入写水位。

游戏服只为 `PLAYER` 域启用 `businessId` 路由，登录按消息中的 `userId` 路由。网关在分发进入世界的请求之前检查登录状态。世界服的 `WorldHandle` 在 `@Domain` 上用 `DomainConstant.WORLD_KEY` 固定在线名单的路由，离线和断线清理也用同一个键。世界服使用一个固定工作线程，最多等待 4,096 个任务。游戏服的 `LOGIN` 和 `PLAYER` 域在缓存未命中时可能同步读取数据库，因此使用虚拟线程。

示例的角色 ID 为正数，玩家域预留 `DomainConstant.GM_KEY`（-1）给 `online_count` 和任务外发起的 GM 请求回调。带域的 MCP 工具优先使用 `@McpTool` 指定的参数键，未指定时使用 `@Domain` 固定键。两者都没有时注册失败，参数键为 0 时在提交前返回 `AI_TOOL_INVALID_ARGS`。

每个游戏服由 Spring 管理一个 `SnowflakeIdGenerator`，新角色和所有 AI 审计日志共用它。使用 `IdLayout.DEFAULT` 时，各游戏服的 `rpc.node` 应互不重复，取值范围为 0–1023。已有用户再次登录同一区服时沿用已保存的角色 ID。

`User.setRoleIdMap` 把传入的数据复制到 `ConcurrentHashMap`，传入 null 时创建空表。
[JacksonJsonCodec](src/main/java/cn/managame/example/data/JacksonJsonCodec.java) 用迭代器写出 `CopyOnWriteArrayList`，
防止业务线程在编码期间执行 `clear()` 造成下标越界。
解码时先写入局部列表，再一次性构造 `CopyOnWriteArrayList` 或 `CopyOnWriteArraySet`，嵌套集合也一样。
升级时参照 [schema.sql](src/main/resources/sql/schema.sql) 为旧表的基本类型列补齐默认值。两个 Map 字段采用允许为空的 MEDIUMTEXT 存储 JSON。
升级前检查已有数字键，重复字段名和 `"01"` 等非规范整数都会导致加载失败。
使用 `new User(id)` 和 `new PlayerAiState(roleId, quotaDay)` 创建对象，主键必须非零。
启动时从 [ai_audit_log.sql](src/main/resources/sql/ai_audit_log.sql) 创建审计日志表。

`GameClient.request` 返回 Netty 的 `Future<GamePacket>`，可通过 `addListener` 接收回调，
也可在事件循环之外调用 `get(timeout, unit)`，超时后调用 `cancel(false)` 丢弃迟到的应答。

玩家登录后才能进入世界。世界服记录每个角色所属的游戏服和本次登录编号。游戏服在玩家路由上发送无消息体的
`LEAVE_WORLD` 通知（1006），登录编号通过 RPC metadata 传递。旧会话迟到的离线通知不会清掉新会话。
游戏服与世界服断开时，世界服清理该节点的角色，重连后玩家需要重新进入世界。连接繁忙拒绝离线通知时会记录告警，
在线人数可能偏高，直到该角色重新进入世界或节点断开。

若任务拦截器拒绝投递 MCP 异步结果，适配器仍会完成原结果并执行一次审计回调。运行时已关闭时改由虚拟线程完成。

玩家断线时，NPC 对话和冷却也按登录编号清理。旧连接断开不会取消新会话的流式对话。删号仍会取消该角色的全部请求。

MCP 鉴权失败返回 401 时会带上 `Connection: close`，让客户端在下次请求时新建连接。

## 运行测试

先从仓库根目录安装框架组件，再在本目录执行：

```bash
mvn -o install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

- `GameServerIntegrationTest` 会在本机回环连接上同时启动 `WorldServerApp` 与 `GameServerApp`（使用 H2 MySQL 模式），端到端验证客户端登录、数据落库及跨服 RPC。
- `AiRuntimeIntegrationExampleTest` 验证游戏服内 `GameRuntime` 与 `managame-ai` 的完整拼装（`@McpTool(routeKey = ...)`、`GameTask.refused`、`opId` 幂等、流式敏感词过滤与决策降级）；配合 [managame-example-ai](../managame-example-ai/README.zh-CN.md) 可与真实 Spring Boot + Spring AI 外部服务完成多区服全生命周期端到端联调。
