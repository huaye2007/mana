# AGENTS.md

Guidance for coding agents working in this workspace. Read it before changing anything.

## Workspace

Eight component projects, a BOM and a benchmark project, Maven with no parent POM, all `cn.managame:*:1.0.0-SNAPSHOT` on
Java 25. The root `pom.xml` only aggregates them, to build all in one command; no project inherits from it. The workspace is the git repository https://github.com/huaye2007/mana (branch `main`).

| Project | Depends on | What it is |
| --- | --- | --- |
| `managame-common` | nothing | `Metadata`, `MetadataKey`, `IdGenerator` (`SnowflakeIdGenerator`, `SequenceIdGenerator`), `FrameworkErrorCodes`, `Metrics` (`cn.managame.metrics`) |
| `managame-network` | common, Netty 4.2.19, the modules it uses (common, buffer, transport, handler, codec-base, codec-http, epoll), never `netty-all` | TCP / TLS / ws / wss servers, HTTP/1.1 server, reconnecting client |
| `managame-runtime` | common, network | `GameRuntime` (the single entry for business logic), routing, `Dispatcher`, `EventBus`, `GameTimer`, HTTP routes |
| `managame-rpc` | common, network | `RpcNode` / `RpcPeer`: calls and notifies between server processes over symmetric TCP connections, membership the application drives, restart detection and admission |
| `managame-ai` | common, network | Thin integration with external AI services: non-blocking HTTP/SSE `AiClient` (`AiDispatcher`), and exposing existing game methods as stateless Streamable HTTP MCP tools (`@McpTool`, `McpTools`, `McpToolExecutor`, `McpHttpHandler`) |
| `managame-data` | common, Caffeine | `SingleRepository` / `GroupRepository` / `LogRepository`: game data in memory, written behind it in batches through the `EntityMapper` and `LogWriter` the application picks; knows no database |
| `managame-data-mysql` | data | `MysqlEntityMapper`, `MysqlLogWriter`: entities and logs in MySQL over JDBC |
| `managame-data-mongo` | data, MongoDB sync driver | `MongoEntityMapper`: entities in MongoDB |
| `managame-bom` | nothing | Versions only: every component and the Netty modules they share, for applications importing several |
| `managame-benchmark` | all, JMH 1.37, H2, MySQL driver, HikariCP | JMH benchmarks per component with recorded baselines (`results/*.csv`), plus `mysqlserver` and `mongo` against real servers; a tool nothing depends on |

## Build and test

- Build everything from the root, which runs the projects in dependency order: common → network → runtime and rpc
  (which do not depend on each other), and common → data → data-mysql and data-mongo, then the benchmark. A project
  built on its own sees another only through the local Maven repository (`d:\maven_repository`), so after changing a
  lower project install it before building the projects above it.
- Tests open real loopback sockets. Run them outside a sandbox, and give the JDK a writable directory for its
  Unix-domain selector sockets:

  ```bash
  mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
  ```

- Use `clean` after deleting or moving classes: stale classes left in `target/` are otherwise packaged into the
  installed jar.
- Tests are JUnit 5 under each project's `src/test/java`. Every behavior change comes with tests; network,
  runtime and rpc tests use real connections rather than mocks. data's tests run on an in-memory `EntityMapper` that
  behaves as a database does; data-mysql's on H2 in MySQL mode, a real database in memory; a real MySQL or MongoDB
  only when `MysqlIntegrationTest` or `MongoIntegrationTest` is given its address.
- managame-benchmark builds last in the root build; on its own, `mvn -o clean package` after the components are
  installed. Its jar stays in `target/` and is never installed.
- A component depends on the modules of a library it uses, not on an aggregate of all (`netty-all`), so an
  application gets few jars and keeps its own choice of the rest; managame-bom pins the versions components share.

## Benchmarks

Every component has JMH benchmarks in `managame-benchmark`, package `cn.managame.benchmark.<component>`, and a
baseline in `managame-benchmark/results/<component>.csv`; its README has the details.

- After changing a component's code, run its benchmarks from `managame-benchmark` and read the comparison:
  `java -Djdk.net.unixdomain.tmpdir=D:\tmp -jar target/benchmarks.jar <component>`. Report results marked
  `WORSE`, `MORE ALLOCATION` or `MORE BYTES`, and look into them before calling the change done. Each result also
  shows CPU per operation by kind of thread (caller, eventloop, other, jvm), GC, Netty's direct memory and bytes on
  the wire; use them to tell where a cost went.
- The machine moves results too. The maintainer's laptop has performance and efficiency cores, and Windows at
  times ran benchmarks on the slower ones, halving every result with the code unchanged: Bench now keeps itself and
  every JVM it starts to the faster cores and tells each how many processors they are, so run it as it is, with no
  affinity of your own, and read results as those of that many CPUs (`the 8 faster of 18 CPUs`). What is left is
  smaller: a benchmark whose threads share those cores moves by some percent between runs. When a result is `WORSE`
  and its allocation did not move, build the code before the change into a jar and rerun with
  `--against=<that jar>` before looking for a cause in the code. Only a difference that holds against it counts; a
  large regression that holds is traced to its cause and fixed, a small one is explained. `unsure` means run again
  on a steadier machine.
- When a change makes a component faster or slower on purpose, save the baseline (`--save`) and commit `results/`
  with the change. Never save over a baseline to hide a regression, nor from a run taken while the machine was
  busy; Bench refuses to save a component during which other programs used more than a tenth of the CPU.
- A benchmark that talks over sockets dials through `CountingSocketChannel`, so its bytes on the wire are counted.
  One with a server side also has a `…ProcessBenchmark` that runs the server in a process of its own
  (`PeerProcess`), whose results show client and server costs apart.
- A new feature on a hot path, or a new component, comes with benchmarks of its own, in the package of the
  component it measures and using only that component and those below it.
- Baselines compare only on the machine they were recorded on, named on their first line.

## Design principles

These come from the maintainer. Follow them, and ask when a change would bend one.

- **Think from first principles.** Design from the requirement, not from earlier implementations or other
  projects' code.
- **Projects stay independent.** Each component can be used on its own: runtime and rpc are separate components
  that know nothing of each other, and an application that uses both joins them in its own code. Do not add
  bridge or integration projects. A project depends only on the projects below it and never mentions the ones
  above or beside it. The one shared place is common's `FrameworkErrorCodes`, the code table every project draws
  from.
- **Discuss before large changes.** Propose the design and confirm intent before broad edits or API changes; the
  maintainer has reverted rounds that went beyond what was asked. Small, clearly requested changes need no
  discussion.
- **Minimal state.** A class holds only the fields its job needs, like a plain Netty handler. Do not wrap what
  Netty already exposes: socket options go through `ServerBootstrap` / `Bootstrap`, any `ChannelHandler` can be
  added as is.
- **Do not use `CompletableFuture` anywhere in this project.** This applies to components, examples, benchmarks
  and tests. Use callbacks for asynchronous results. When a caller must wait for submitted work, use the
  executor's own task handle.
- **Simple over rare cases.** Do not build mechanisms for situations that seldom happen; they are hard to
  maintain and cost speed. Document what happens instead: an answer written while a peer's only connection is
  being dialed again is lost, rather than held for the connection to come back. Name methods plainly for what
  they do (`call.fail(code)`, `pending.failAll(code)`).
- **Correctness comes from structure and order, not bookkeeping.** Do not keep counters of operations in flight (adds
  in progress, tasks pending) to make close or shutdown correct: a design that needs one lets things race that the
  lifecycle should order. GameData closes last, after the business threads have stopped, so no insert races with it;
  waiting for work to finish reads the state the structure already has (an executor's own queues).
- **The network layer never stores connections.** The application creates, maps, keeps and closes them
  (`ConnectionMapper`). RPC is the deliberate exception: an `RpcPeer` holds its connections because calls travel
  over them.
- **Protocols belong to the application.** The framework defines no client packet format; `Dispatcher` takes any
  decoded message plus one callback in the application's format, which receives a `HandleResult` (`code`, `data`,
  `args`) for every outcome. A failure is its code and string args (`fail(code, args...)`), handed over as they are
  for the application to place, in its failure packet's body say; HTTP shows a text rather than args, which its
  codec's `encodeFailure(code, args)` makes from them. A session (the connection, the role it
  is logged in as) is the application's and never a `Context`: its entry builds each message's context (who acts,
  the message's metadata) when it dispatches, and the answer goes back through the callback, which holds the
  connection; pushing to a player outside a request goes through the application's own map of roles to sessions.
- **Components carry no business concepts.** rpc knows nodes by id only: what a node is for (game, world, gate)
  travels in its handshake `Metadata`, and grouping peers and picking one for a key are the application's.
  Message fields such as `command`, `businessType` and `businessId` are carried as is, never interpreted.
- **Reference counting follows Netty.** Bodies are `ByteBuf`s, never copied on the way; RPC messages are
  `ReferenceCounted` through them. What is handed to the framework becomes its own; what the framework hands to a
  callback is released when it returns. What an entry holds for a task goes back at the end of its `run` and in its
  `GameTask.refused`, which runs instead when an interceptor or a refusal keeps it from running.
- **One entry for business logic.** Each game server process shares one `GameRuntime` across all domains.
  Business code follows the same routing and ordering rules with virtual threads and fixed platform threads.
  The virtual thread executor caches one entry per key and allocates its waiting queue on demand. Idle entries expire.
  Only the three-argument `virtualThreads` can limit the number of cached keys. Both built-in executors
  start each task with a clear interrupt status. Bind each task's context with `ScopedValue`. Disable
  `InheritableThreadLocal` inheritance on threads created by the runtime, its built-in executors and GameTimer.
  Player requests, events, timers, HTTP and RPC (through the application's own RpcHandler) all run through
  `GameRuntime.execute`. Tasks with the same `(domain, routeKey)` run one at a time in submission order.
  Work that comes back from another route (a visit to another player's route) goes on
  through `GameRuntime.execute(context, task)` with the context to continue on; a game task that needs a result from
  another route uses `runtime.call(domain, key, task).then(onResult)`. Submit once with `then` in the original task.
  With `.then(onResult, onFailure)`, a target function that throws hands the original exception to `onFailure`
  on the caller's route and context. The game then answers the request. The target still reports the exception.
  If queuing that callback fails, suppress the delivery failure on the target exception.
  An interceptor refusing the target skips both callbacks and fails the request as usual.
  The target task receives the route key. For an explicit target context use `runtime.call(target, task, onResult)`.
  Both forms run two `GameTask`s, one on the target route and one back on the caller's route with its original context.
  Neither waits or is refused for load or shutdown, so what was accepted finishes what it began. Work that comes
  back from outside the runtime (an RPC callback) goes on through the `Continuation` its task took with
  `GameRuntime.continuation()`: it is the task's own work going on, so no load refuses it, only a runtime shut down,
  and it holds the runtime and the context and counts nothing. Any other caller is
  an entry, and shutdown refuses entries first and shuts executors down once none has work. A
  timer due once is the exception among entries: it has no later firing to make up for one refused, so it passes the
  limits on load, and is lost only to a runtime shut down. So does what has already happened outside and has no
  second try, a player's connection closing or another server disconnecting: its clearing up goes in through
  `GameRuntime.handOn(context, task)`, which no load refuses, since refusing it would only leave a route's state out
  of step with what happened; requests, which a source can send again, stay with `execute`. Timers by key are a `TimerGroup` (`timer.group()`)
  that the application keeps with a route's state in memory and uses from that route's tasks; `GameTimer` keeps none,
  and a group keeps no context: each timer takes one as it is set, the calling task's or one passed with it, as every
  task goes to the runtime with its own. Cancelling a group's returned `Scheduled` from any thread removes only its
  own registration, even if the key has been reused. All timer types validate the domain and nonzero key before scheduling.
  A timer firing cancelled while queued skips task interceptors as well as the task and its refusal callback.
  A late wheel attempts a periodic firing once, counts any further missed periods in one update and resumes
  at the first future time on the original schedule.
  A request is answered whether its task is accepted or refused. What runs around every task (a trace id in the logs,
  `context.put`, saving what a task changed) is a `TaskInterceptor` of the runtime (`GameRuntime.builder().intercept`),
  around every task whatever its entry, a continuation included. What is about a request (a login check, a feature
  switched off while it is fixed, a limit by kind of message) is a `HandleInterceptor` of the Dispatcher
  (`Dispatcher.builder(runtime).intercept`): around each `@HandleMethod`, once for a message, on the handler's route,
  given the handler's `Method` and the message, and shared by every entry that dispatches; not around what continues
  the request, an event or a timer, which a check that changed its mind meanwhile must not refuse half done. A
  `before` of either refuses by returning false, answering a request it refuses itself; a refusal is no error.
- **Every context has the same fields:** `domain` (int), `routeKey` (long), `businessType` (byte),
  `businessId` (long) and `Metadata`. A `Metadata` never changes, so contexts, threads and the wire share one freely;
  `context.put(key, value)` gives that context a new one (`Metadata.with`), so that a `TaskInterceptor`, the one
  place around every task, adds what the task and what it starts read, such as a trace id. Nothing else of a context
  changes. Each task has a context of its own where the framework makes it (a message, an event, an HTTP request, a
  firing of a periodic or cron timer set with a `GameContext`, which is copied), so what is put is that task's and
  what continues it.
- **Business code chooses handler routes.** Register executors with `domain(id, executor)` and declare the domains
  that may use the source's business id with `businessIdDomains(List.of(PLAYER))`. At registration a named message
  member on `@HandleMethod`, `@EventMethod` or `@HttpMethod` takes priority over a nonzero fixed long key on
  `@Domain`. A method's Domain replaces the class annotation. A handler with neither key must belong to a declared
  business id domain or registration fails. A selected key of zero or null fails routing without fallback.
  Read a named member through a no-argument method, getter or field compiled to a method handle at registration.
  Preserve the source's business identity regardless of the route. An unrouted source may carry zero.
  GameRuntime requires a nonzero destination key for execute, handOn, both forms of call and all timers.
  HTTP has no source business id. Require a member or fixed key when registering each endpoint.
- **Handlers are annotated and registered in batches at startup:** `@HandleMethod`, `@EventMethod`,
  `@HttpMethod`, placed by `@Domain`. A handler takes one message parameter, optionally preceded by its context.
  Dispatcher and EventBus match exact classes. Require concrete classes or arrays at registration.
  Register a generic override once under its concrete signature. Keep inherited overloads visible.
  During routing, Dispatcher answers INVALID_ROUTE_KEY for IllegalArgumentException and logs and answers
  RUNTIME_EXECUTION_ERROR for other runtime exceptions. No task has started at that point.
  A `@HandleMethod` returns its `HandleResult` (`ok(data)`, `fail(code, args...)`), or is void when the answer
  comes later through its `HandleContext` (`reply` / `fail`), so success, failure and a later answer reach the
  application one way; only a void method answers later, and null from any other is a bug, answered with
  `RUNTIME_EXECUTION_ERROR`. An `@HttpMethod` returns any result: an `HttpResult` (`code`, `data`, `msg`) for an API's
  common shape, a type of its own that the codec writes for a format the other side fixes, or a `FullHttpResponse`;
  its failures go to the codec's `encodeFailure` whatever it returns. Only the first HTTP answer may encode a
  response. Release reference-counted duplicates and any data discarded by the basic codec on failure.
  Game logic hands its failures up as it hands up
  its results and never throws them. Exceptions reach the error handler and fail the request with
  `RUNTIME_EXECUTION_ERROR` by default.
  Registrations are immutable once built. `@Cron` methods (registered with `GameTimer.register`) are the exception:
  they run at calendar times on a fixed route, so the annotation requires `domain` and a nonzero `routeKey`, and they take no
  message, only optionally their `GameContext`.
- **One clock and time zone for the game.** Business code and all game timer deadlines use `GameTime`, whose zone
  is set once (`GameTime.setZone`), never per annotation or call. `after` measures a game duration and `at` takes
  epoch milliseconds. Both run once and bypass load limits. `advance` shifts the current clock cumulatively.
  Clock changes signal each open wheel to reschedule pending deadlines asynchronously. A jump across several
  periods or cron times attempts one firing. Rewinding leaves each registration's next deadline in place.
  A zone change recalculates cron matches in that zone. Infrastructure timeouts, warning limits and elapsed
  time measurements still use the monotonic clock.

## Names and API conventions

- Names the maintainer chose; keep them: `GameTask` (not ContextTask), `GameContext.copyOf` (not "derive"),
  `RequestContext` with `reply` / `fail`, `HttpExchange`, `RpcNode` (this process), `RpcPeer` (another process,
  connected either way, possibly over several connections), `RpcRequest` (with `requestId`) / `RpcNotify`
  (without) / `RpcResponse` (`requestId`, `code`, `metadata`, `body`), `node.createPeer` / `removePeer`,
  `node.peer(id).call(request, callback)` with `RpcCallback.onResponse(request, response)`, `peer.notify(notify)`,
  `node.broadcast(peers, notify)`, `RpcHandler.handleMessage(RpcPeer rpcPeer, Connection connection, Object msg)`
  answered with `rpcPeer.reply(connection, response)`, its `onConnected(rpcPeer)` / `onDisconnected(rpcPeer)`,
  `incarnation` (a running instance of a node), `node.close()`, `RpcAuthenticator`, handshake and heartbeat (the
  internal frames).
- rpc decisions the maintainer made: TCP only; waiting calls belong to the `RpcPeer`, under its own request ids,
  so an answer may come back on any connection of the same instance, and they fail at once when the peer's last
  connection closes; a callee pushes back by pausing reads with Netty's `autoRead`, with no API of rpc's own; a
  route key hashes to a fixed connection and
  falls back to another one up while that one is down; heartbeats are the dialing side's; there is no Goodbye or
  drain protocol, as a node announces going offline itself; callbacks never run on the calling thread; one time
  wheel per node does all its timing (call timeouts, heartbeats); the handshake negotiates nothing, so the nodes
  of a cluster share one protocol version, heartbeat interval and largest frame; a call fails with `RPC_UNAVAILABLE`
  when its peer is not there and `RPC_OVERLOADED` when it is but can take no more, since a caller answers the two
  differently; every node hears its peers connect and disconnect through its one `RpcHandler`, which also receives
  their messages, as network's `ConnectionHandler` hears a connection open, read and close: there is no separate
  listener, and it is where an application clears what it kept for a peer that left. The first completed handshake
  fires onConnected and the last disconnection fires onDisconnected. On replacement the disconnect callback
  sees the departing incarnation and metadata before the new instance becomes visible.
  A frame awaiting dispatch must still belong to the current session and slot. Work already dispatched may
  overlap a restart. Removal reserves the node id until its last disconnect callback returns. Retry delays
  vary by up to 20% around exponential backoff within the configured bounds. Equal bounds give a fixed delay.
  For application packet types, configure Netty's MESSAGE_SIZE_ESTIMATOR on the client and server to count
  packets waiting for encoding against the write water marks. A refused Connection.write leaves ownership
  with the caller. RPC takes ownership on refusal too.
- data names and decisions the maintainer made: `GameData` with `GameData.builder()`, `SingleRepository<ID, E>`
  (by `@Id`), `GroupRepository<MK, E>` (groups by `@GroupKey`, `GroupKeys.of(...)`, a map per group by `@MapKey`,
  `MapKeys.of(...)` for several), `LogRepository<E>`, repositories as empty subclasses the builder creates, registered
  as a collection with the `EntityMapper` or `LogWriter` that keeps them (`repositories(mapper, types)`,
  `logRepositories(writer, types)`). managame-data knows no database: MySQL and MongoDB are projects of their own
  (`MysqlEntityMapper` with `@Table`, `MongoEntityMapper` with `@Collection`, `MysqlLogWriter`), and where logs go,
  such as a service over HTTP, is the application's `LogWriter`. Each mapper and writer classifies transient failures.
  Retry the original operation immediately once. Split rejected batches into individual writes and send final
  failures to `DataErrorHandler`, even if no row succeeded. Do not queue failures for later rounds.
  A change set keeps one change per row. A row changed during a write gets a new change.
  Each batch contains at most `batchSize` rows, including replacements (`DELETE_INSERT`). Group keys have no
  effect on batching or retries. A mapper's transaction covers only its own call to write.
  Assign a fresh id to each new item, including one replacing a deleted item in the same slot.
  Update ordinary fields on the existing entity without changing its keys.
  To move a row between groups, delete the original and copy its data into a new object for the destination.
  Grouped inserts and deletes share a round boundary across segments, including when the copy retains the same id.
  When a business thread crosses that boundary, it takes only the affected group's changes for the writer.
  Retry an INSERT as INSERT. Applications assign unique ids. Both built-in mappers reject an UPDATE of
  a missing row. An ordered INSERT may use InsertFailureException to report a confirmed prefix and retry
  the remaining rows from the original encoding. If a write may have committed and cannot be safely replayed, throw
  `UnknownWriteResultException` so the batch goes to the error handler without replay or splitting.
  Applications coordinate the release and reuse of business keys outside the asynchronous writer.
  Backends handle vendor-specific retry rules and write each batch transactionally or each row idempotently.
  Repositories have no hooks, and the builder no settings, for what only some applications need. Every read of the
  database, by either kind of repository, goes through the `EntityMapper` with its `EntityType`, so an application
  that answers some loads itself (the data of a role created minutes ago, which no table has yet) extends
  `DelegatingEntityMapper` around the real mapper, and works out what a type is once, in `prepare`, by a rule of its
  own such as the name of the key field; the framework has no annotation or concept for it.
  Record the original id, group key and typed map key components. Mappers read keys with `change.value(type, field)`
  and ordinary fields from the live entity at write time. Keep entity keys private and constructor-assigned where
  possible. A write uses the id validated at registration even during an invalid callback. Check a definitively
  rejected individual insert against storage. Block further writes to that id on conflict or failed verification
  for the life of GameData. MongoDB accepts an identical insert replay and rejects a different document at the id.
  MongoDB replacements are atomic per document. The mapper never starts a multi-document transaction.
  Refuse pure writes after close before loading and reject creation before invoking the factory. Reads may continue.
  At build time `EntityType.of` checks that every saved Map or Collection on entities and table logs is
  initialized to a concurrent implementation safe for traversal by the writer. Reject null, ordinary and read-only
  collections and synchronized wrappers. `EntityField.valueType()` resolves inherited element types and selects
  concurrent implementations for nested Map, List and Set interfaces. Require concrete element types at every level
  for default decoding. A field-specific codec must restore nested concurrent collections itself.
  `EntityField.set` restores subclasses and rejects
  plain collections from codecs on load without scanning every decoded element. A BSON null for a map or
  collection field keeps its constructor value. Treat saved byte arrays as immutable once published,
  including arrays inside collections. Replace the array to update its contents so a writer or a retry
  can keep reading the original bytes. When changing several slots, reuse the group's `GroupKeys` and
  prefer `update(groupKey, mapKey, change)` when the caller already has both keys. Codecs iterate over lists
  because a concurrent clear can invalidate an index. The caches are plain Caffeine, `Caffeine.newBuilder()
  .expireAfterAccess(cacheExpire)` with no further tuning or wrapper. Read individual ids with `get(id)` so concurrent
  readers share a load for each key. Keep `loadGroup` for groups and `loadTable` for preloading.
  What reads return is handed over as is, without unmodifiable wrappers: it is for reading. Game data has only these two
  shapes plus logs. At build time MySQL creates missing tables and ordinary columns by default. An explicit
  `@Column(type = ...)` on an ordinary unindexed String field can grow a VARCHAR or advance through
  VARCHAR → TEXT → MEDIUMTEXT → LONGTEXT. Preserve existing attributes. Never narrow a column or widen keys,
  generated columns, log tables or implicit types. Disable widening with `createMissing(false)`. An existing table
  needs a NOT NULL id and a primary or unique key on the full id alone. Entity ids must be nonzero integers or nonblank strings.
  MySQL requires NOT NULL on id, group and map keys, and a non-null DEFAULT on every primitive field of an
  entity or log base table. Numeric id DEFAULT 0 is only a schema placeholder. Check schema and log partition
  existence through database metadata. Prepare a new log partition outside the write transaction.
  Use JDBC exception types for retries. Only an explicit transaction rollback permits replay after a failed commit.
  In MySQL, prepare one fixed SQL statement per operation and query shape. Batch inserts, updates and deletes
  with JDBC `executeBatch`. Write all non-key columns on update. Check uncertain or zero counts by individual id.
  MongoDB requires acknowledged writes. MongoDB group and map keys must be stored explicitly, even when zero.
  Validate all repository and entity declarations, prepare log writers before entity mappers, then preload.
  Reject duplicate ids within each loaded group and across a preloaded table. Restore all keys changed by an
  update callback and reject the change. Buffer sorted sets and writable key sets as lists, and sorted maps as
  concurrent hash maps. Reject key collisions when filling the constructor's sorted map.
  MySQL String ids and group keys use utf8mb4_0900_bin. For on-demand groups MySQL and MongoDB
  create a non-unique index on the `@GroupKey` fields alone unless an existing index starts with all those fields.
  Skip group index checks and creation for preloaded types. Keep existing indexes and id checks.
  `@MapKey` is the in-memory lookup key. The application serializes changes to one entity or the same group and map key,
  even across different ids. Order deleteGroup with all changes to that group. Reads may overlap changes.
  Only GroupRepository checks for duplicates within a group. Its delete
  checks that the slot still holds the supplied id. MySQL validates integer and string column types for
  `@Id`, `@GroupKey` and `@MapKey` at build, including with `createMissing(false)`. Integer columns for keys must
  cover the full signed Java range. The application assigns old rows to groups and slots when adding columns. The mappers
  never drop or change existing indexes, and `createMissing(false)` leaves schema management to the application. Log
  tables stay the application's, but for MySQL log partitions created `LIKE` their base table. A MySQL column is the
  type of its field (a field kept as JSON is MEDIUMTEXT), `@Column` naming a type or a DEFAULT for one field, and a NULL
  column leaves the field as the constructor made it. A field is kept otherwise by a `ColumnCodec` that the mapper's
  `columnCodecs` function picks, asked once for each field at build with its `EntityField`; no codecs are built in.
  Mark concrete repositories with `@Repository` for application discovery. Explicit registration works without it.
  Use `repositories` for all entity repositories. Put `@Preload` on the repository class to read the whole table
  through `loadTable` at build, keep it in memory without expiry and list it with `all()`. Both levels of a grouped
  `all()` result are live and for reading only. Pass the loading policy through `EntityType.preloaded()`. Reject `@Preload` on logs.
  The registration method selects the backend role even when one instance implements both interfaces.
  The framework wraps no database API: the application queries its own `DataSource` or
  `MongoDatabase`, calls `flush()` first to read the newest, and changes the rows repositories hold only through them,
  so repositories expose no reload or manual eviction. Game servers trade strong consistency for speed: data is eventually consistent,
  with no atomicity across entities or types, by design. Entities are got by id in each task and never kept across
  tasks; the framework does not guard against a kept instance. `errorHandler` is required, since logging a failure
  loses it. Entity writes and log writes never affect each other: each has its own writer, rounds and thread
  (`game-data` with `game-data-write-N`, and `game-data-log`), `flush()` writes entities and `flushLogs()` logs.
- data's packages split by who uses them: `cn.managame.data` for business code (GameData, repositories, keys,
  failures), `annotation` for repository and entity annotations (`mysql.annotation`, `mongo.annotation` in the backend projects),
  `spi` for what a backend implements and reads (`EntityMapper`, `LogWriter`, `EntityType`, `EntityField`, read-only
  `Change`, `RetryableFailures`, `InsertFailureException`, `UnknownWriteResultException`, `DelegatingEntityMapper`), and `internal` for the implementation: public only to be
  reachable across packages, marked not API, with no `module-info.java`. A helper used by one package stays
  package-private there.
- ai names and decisions: `managame-ai` depends only on `common` and `network` and knows nothing of `GameRuntime`; one
  `AiClient` (pooled Netty HTTP/1.1 + SSE transport with `autoRead` stream backpressure, `AiDispatcher` capturing the
  caller's continuation and `Metadata` from `request.context()`) and one `McpTools` (`McpToolExecutor` with startup
  `prepare` and off-thread `complete`, 30s default timeout narrowed by `X-Ai-Timeout-Ms`) serve the whole process over a
  single shared daemon time wheel (`AiTimer`). Packages split into `cn.managame.ai` (`AiClient`, `AiRequest`,
  `AiResult`, `AiCall`, `AiCallback`, `AiStreamEvent`, `AiStreamListener`, `AiCodec`), `mcp` (`McpTools`,
  `McpHttpHandler`, `McpToolDefinition`, `McpToolContext`, `McpToolCall`, `McpToolResult`, `McpToolInterceptor`,
  `McpToolHandler`, `McpToolProxy`), `annotation` (`@McpTool`, `@McpParam`), `spi` (`AiDispatcher`, `McpToolExecutor`),
  and `internal`.
- Error codes live in `FrameworkErrorCodes` (common): RPC 2001–2999, runtime 3001–3999, data 4001–4999, AI 5001–5999. Failures
  of a request reach its callbacks as codes; misuse throws `IllegalArgumentException` (bad argument) or
  `IllegalStateException` (missing setting, wrong state).
- A method that sends one message returns network's `WriteStatus` (`connection.write`, `peer.notify`,
  `peer.reply`), not a boolean; one that sends to many returns how many accepted it.
- Builders validate eagerly, and `build()` / `start()` return a ready object with no "not started" state.
- What a builder registers in bulk (handlers, interceptors, repositories) it takes as a `Collection`, never as
  varargs, so an application, or a container that scans annotations, hands over what it gathered as is:
  `register(handlers)`, `intercept(interceptors)`, `repositories(mapper, types)`.
- Netty EventLoop callbacks never block, and business logic never runs on EventLoop or timer threads: they hand
  work to the runtime (or, in a component used on its own, to the application's executor).

## Code style

- Match the surrounding code: compact methods, Javadoc on public API that states behavior, threading and
  failure modes, few inline comments, records for values, sealed interfaces for closed sets.
- Log with `System.Logger`, the JDK's own facade, never a logging library: an application routes it to Logback, Log4j 2
  or java.util.logging with a bridge, changing nothing here. Loggers are named `cn.managame.<component>`, and below it
  by area (`cn.managame.runtime.timer`), so one setting turns a component's logs up or down. Levels: ERROR when
  something is lost or handed to an error handler; WARNING when work is refused, skipped or retried; INFO for
  lifecycle (a server listening or closed, a peer joining or leaving, a component started or shut down, what was
  registered); DEBUG for detail per connection, call or round. Never log per message at INFO, and build DEBUG messages
  in a Supplier, so a level that is off costs nothing.
- Report metrics through common's `Metrics`, never a metrics library: the application binds it to its backend as it
  bridges `System.Logger`. A component takes it as a builder setting, `metrics(Metrics)`, `Metrics.noop()` by default,
  never from a global (a network listener also takes a name, its `listener` tag). Metrics are named `managame.<component>.<area>.<what>`, after the loggers. Meters are created
  at build, or when what they measure is added (a domain, a peer), and kept in fields, so an event costs one call with
  no tags built; tag values come from small sets (a domain, an error code's name, a node id), never player ids or
  route keys. What a component already counts or holds is reported as a gauge or a counter read when the backend
  collects, not counted again on the hot path. Every component reports what it refuses, what fails and what it holds.
  network and rpc also report what goes through them. Data reports by entity and log type what its caches, change
  sets and log queues count anyway, the numbers of `stats()`, all read when the backend collects. Runtime reports
  only by domain. It counts executions, exceptions, refusals and skipped timer firings and exposes total and maximum
  pending tasks. Bind `tasks.executed` to the executor's `completedTasks()` reader when available (striped), otherwise
  increment it once when a task finishes. On built-in executors, one scan supplies both pending gauges. The other
  gauge can reuse a scan once within 10 ms. Only collectors time these readings. Direct executor queries and
  shutdown checks always use live queues. Only explicit `slowQueue` or `slowTask` logging times tasks.
  Queue warnings at task start are limited to one per domain every five seconds. Execution warnings at
  task completion are independent. Both include the route and business identity. RPC reports
  latency through common's `LatencyBuckets` as counters and reads no clock for metrics under `Metrics.noop()`.
- Keep test fixtures small and readable; tests double as usage examples (for instance
  `PlayerGatewayExampleTest` shows an application-defined player gateway).

## Documentation

- Every project has a README in English (`README.md`, the default) and in Chinese (`README.zh-CN.md`). Each
  links to the other on its first line.
- When public API or behavior changes, update both READMEs in the same change and keep their code samples in
  line with the current API.
- Samples show a handler with its message alone. Its context appears only where the sample reads a business field from
  it or answers later: most handlers need neither, and a sample is what people copy.
- Update this file when a convention changes.
