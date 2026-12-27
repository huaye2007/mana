English | [中文](README.zh-CN.md)

# managame-example

Reference game server application assembled with plain Spring (`spring-context`) over `managame-network`, `managame-runtime`, `managame-rpc`, `managame-ai` and `managame-data-mysql`.

## Processes

- [WorldServerApp](src/main/java/cn/managame/example/WorldServerApp.java): standalone world server process hosting only the `WORLD` domain, `RpcNode` and `WorldHandle` (no MySQL or client gateway).
  ```
  -Drpc.node=1 -Drpc.port=7101
  ```
- [GameServerApp](src/main/java/cn/managame/example/GameServerApp.java): game server process wiring `DataConfig` (`UserRepository`, `PlayerAiStateRepository`, `AiAuditLogRepository`), `GameServerConfig`, `RpcConfig`, `AiConfig` (`AiClient` with `AiDispatcher` and `X-Game-Server-Id`, `@McpTool(routeKey = ...)` endpoint with `McpToolExecutor`, independent NPC/GM Bearer token rotation, `GameTask.refused` handling and write-tool audit logging) and login/world/AI services (`NpcAiService` with persisted dialogue epochs, per-player quota/cooldown, disconnect stream cancellation, sensitive-word filtering and degrade switch). Lifecycle is ordered via `SmartLifecycle` and `@DependsOn` (`McpEndpoint.stop -> NetworkServer / RpcNode -> AiClient / McpTools -> GameRuntime -> GameData -> DataSource`).
  ```
  -Drpc.node=2 -Drpc.peers=1=127.0.0.1:7101 -Dgame.port=7001 -Dai.mcp.port=8082 -Dai.service.url=http://127.0.0.1:8081/api/ai -Dmysql.user=root -Dmysql.password=...
  ```
- [ClientMain](src/main/java/cn/managame/example/client/ClientMain.java): sample TCP client that connects to the game server, logs in, and enters the world via RPC.

The repository classes use `cn.managame.data.annotation.Repository` for discovery. `DataConfig` registers all three
explicitly and uses `@Bean` to expose the instances created by GameData to Spring.

The gateway and client both set Netty's `MESSAGE_SIZE_ESTIMATOR` to `GamePacketCodec.SIZES`. While a packet
waits for encoding, its estimated size includes the 4-byte length, 12-byte header and serialized protobuf body.

The game server enables business id routing for `PLAYER` only. Login uses `userId` from the message. The gateway
checks login before routing a request to enter the world. `WorldHandle` sets `DomainConstant.WORLD_KEY` on
`@Domain` and uses the same key for disconnect cleanup. One fixed worker serves the online roster with
a limit of 4,096 waiting tasks. The game server uses virtual threads for `LOGIN` and `PLAYER` because a cache
miss can block on a database read.

The example uses positive player IDs and reserves `DomainConstant.GM_KEY` (-1) in the player domain for
`online_count` and GM callbacks started outside a task. A routed MCP tool uses the argument named by
`@McpTool` or the fixed key of its `@Domain`. Registration rejects a missing rule. A zero argument fails the
call with `AI_TOOL_INVALID_ARGS` before submission.

Each game server uses one Spring-managed `SnowflakeIdGenerator` for new roles and all AI audit rows. Give each
game server a distinct `rpc.node` in the range 0–1023 for `IdLayout.DEFAULT`. A returning user keeps the stored
role ID for that server.

`User.setRoleIdMap` copies its argument into a `ConcurrentHashMap`. Passing null creates an empty map.
[JacksonJsonCodec](src/main/java/cn/managame/example/data/JacksonJsonCodec.java) writes `CopyOnWriteArrayList`
through its iterator so a concurrent `clear()` cannot invalidate an index while the writer encodes the list.
It buffers the elements locally and constructs each `CopyOnWriteArrayList` or `CopyOnWriteArraySet` once, including nested collections.
When upgrading, add defaults for primitive columns in the existing tables as shown in
[schema.sql](src/main/resources/sql/schema.sql). The two maps use nullable MEDIUMTEXT with JSON content.
Check existing numeric keys before upgrading. Duplicate names and noncanonical integers such as `"01"` fail loading.
Create users with `new User(id)` and AI state with `new PlayerAiState(roleId, quotaDay)`. Both ids must be nonzero.
Startup creates the audit table from [ai_audit_log.sql](src/main/resources/sql/ai_audit_log.sql).

`GameClient.request` returns Netty's `Future<GamePacket>`. Use `addListener` for a callback or
`get(timeout, unit)` outside the event loop. Call `cancel(false)` to discard a late reply after a timeout.

Players must log in before entering the world. The world tracks each role by the sending node and a login ID
carried in RPC metadata. On logout the game server sends a bodyless `LEAVE_WORLD` notification (1006) on the
player route. A delayed notification for a previous login leaves the current one online. If the RPC connection
is lost, the world removes the roles of that game server. Clients re-enter after reconnection. A notification
refused by a busy connection is logged, so the count can stay high until re-entry or disconnection.

When a task interceptor refuses delivery of an asynchronous MCP result, the adapter completes the original
result once, including audit callbacks. If the runtime has closed, completion runs on a virtual thread.

Player disconnect cleanup uses the same login ID for NPC calls and cooldowns. An old connection closing
cannot cancel a new session's stream. Deleting a role still cancels all its calls.

The MCP endpoint sends `Connection: close` with a 401 response so a client opens a new connection for its next request.

## Run tests

Install the framework from the repository root first, then run:

```bash
mvn -o install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

- `GameServerIntegrationTest` boots both `WorldServerApp` and `GameServerApp` (with H2 in MySQL mode) over real loopback TCP/RPC sockets and verifies login, persistence and cross-process RPC end to end.
- `AiRuntimeIntegrationExampleTest` verifies `GameRuntime` + `managame-ai` wiring (`@McpTool(routeKey = ...)`, `GameTask.refused`, `opId` idempotency, streaming content filter and decision fallback); pair with [managame-example-ai](../managame-example-ai/README.md) to run the full multi-server lifecycle suite against a real Spring Boot + Spring AI external service.
