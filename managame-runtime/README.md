English | [中文](README.zh-CN.md)

# managame-runtime

One `GameRuntime` serves every domain in a game server process. Whatever starts the work (a player's request, an event, a
timer, a request from another server, an HTTP call, a callback bringing a result back) runs as a `GameTask` through
`GameRuntime.execute`, with a context that says where and for whom it runs. Tasks with the same domain and route key
run one at a time in submission order. Tasks on different routes may run in parallel.

```
messages ──────── Dispatcher ──┐
events ────────── EventBus ────┤
timers ────────── GameTimer ───┼──> GameRuntime.execute(context, task) ──> the domain's RouteExecutor
HTTP ──────────── HttpRoutes ──┤                                            one at a time per (domain, routeKey)
callbacks ─────────────────────┘
```

Depends on managame-common and managame-network (for HTTP).

## Quick start

```java
static final int PLAYER = 1, GUILD = 2, WORLD = 3;
static final byte ROLE = 1;

GameRuntime runtime = GameRuntime.builder()
        .domain(PLAYER, RouteExecutors.virtualThreads())
        .domain(GUILD, RouteExecutors.virtualThreads())
        .domain(WORLD, RouteExecutors.striped(1))
        .businessIdDomains(List.of(PLAYER))
        .build();

runtime.execute(GameContext.of(PLAYER, 1001, ROLE, 1001), context -> players.get(context.businessId()).levelUp());
```

## Contexts

Every piece of business logic runs with a `Context`:

| Field | Type | Meaning |
| --- | --- | --- |
| `domain` | int | The execution domain, such as player, guild or world; it selects the executor and the ordering rule |
| `routeKey` | long | Tasks of one domain with the same key run one at a time |
| `businessType` | byte | The kind of `businessId`, such as role or guild; 0 when there is none |
| `businessId` | long | Whom the task is for, such as the acting player |
| `metadata` | `Metadata` | Application fields carried along, such as a trace id |

- `GameContext` is the plain context: `GameContext.of(domain, key)`, `GameContext.of(domain, key, type, id)`
  or `new GameContext(domain, key, type, id, metadata)`.
- A source passed to `Dispatcher` may have key 0 before routing. Every task destination needs a nonzero
  `routeKey`, including `execute`, `handOn`, both forms of `call` and all timers. Negative keys are valid.
  Use `runtime.checkRoute(domain, key)` to validate a destination before starting asynchronous work.
- Inside a task, use `Context.current()` to get its context. Use `Context.hasCurrent()` to check whether a
  task is running on this thread.
- `GameContext.copyOf(context)` is a plain copy for new work about the same subject, with the route and the metadata
  the context has now. A copy of a request cannot answer that request.
- `context.put(key, value)` sets one value in the context's metadata, for what runs around every task to add what
  the task reads; see [Interceptors](#interceptors). A `Metadata` itself never changes: the context takes a new one,
  so only that context shows the value, and what took its metadata before, a copy or the source of a dispatched
  message, keeps what it took. Nothing else of a context changes.
- `RequestContext` adds `reply(result)` and `fail(errorCode)` for work someone waits on. Only the first answer
  counts, and it may come from any thread, also after the task returned. A request is always answered: if its task
  throws, the runtime fails it with `RUNTIME_EXECUTION_ERROR`, and if `execute` refuses its task, with the refusal's
  code. `fail(errorCode, args...)` adds strings, such as the values the code's message shows, for the source to place
  in its format; an HTTP request shows a text instead, which its codec makes from them.

### Continuing on a route

Player 1001 asks for player 1002's level. The game provides the lookup method `playerService.getLevel`.
The handler receives player 1001's request context as `request`.

```java
runtime.call(PLAYER, 1002L, playerService::getLevel)
       .then(request::reply);
```

The call uses two `GameTask`s.

1. `call` runs `playerService.getLevel(1002L)` on player 1002's route. The target player's ID serves as both
   the route key and the method argument.
2. `then` returns to player 1001's route and calls `request.reply(level)` to send the level to player 1001.

Submit the call with `.then(...)` in the game task that prepared it. Without `.then(...)`, neither step runs.
Submitting the call twice or from another context throws `IllegalStateException`.

The target task uses `GameContext.of(domain, key)`. To supply a business identity or metadata, use
`runtime.call(target, task, onResult)` with a full `Context` and a no-argument `Callable`. Both forms queue the
callback on the original route with the original context.

Both forms throw `IllegalArgumentException` before submission if the target domain is unregistered or the key is zero.
The caller can catch it and answer the request with its own error code.

Other tasks on that route may run between the two steps, so read the current state in the callback. Neither step
waits for the other, on virtual or platform threads.

By default, if the target function throws, the runtime skips the success callback and fails the request with
`RUNTIME_EXECUTION_ERROR`. Use `.then(onResult, onFailure)` to handle the exception in the game, for example to
answer with a specific error code.

```java
runtime.call(PLAYER, 1002L, playerService::getLevel)
       .then(request::reply, cause -> request.fail(PLAYER_QUERY_FAILED));
```

- A normal return, including `null`, invokes only `onResult`. If the target function throws, only `onFailure` runs,
  with the original exception. Either callback runs on the caller's route with its original context.
- With `onFailure`, the game is responsible for answering the original request. The target task's interceptors and
  the runtime's `errorHandler` still see the exception. A callback that throws follows normal task error handling.
- An interceptor refusing the target skips both callbacks and fails the request with `RUNTIME_EXECUTION_ERROR`.
  Invalid routes still throw synchronously.
- If sending the default failure reply or queuing `onFailure` throws, the error handler receives the original
  target exception with the delivery exception in `getSuppressed()`.

Use `runtime.execute(context, task)` when the result needs no further handling on the original route. On a virtual-thread
route, a blocking call such as a database query holds up only its own key, so the task can call it directly.

### Handling disconnects and other external notifications

`runtime.handOn(context, task)` is for what has already happened outside the runtime and has no second try, such as a
player's connection closing or another server disconnecting, whose clearing up must run:

```java
@Override public void onInActive(Connection connection) {           // on the EventLoop, which is no game task
    long roleId = connection.get(SESSION).roleId();
    runtime.handOn(GameContext.of(PLAYER, roleId, ROLE, roleId), context -> players.leave(roleId));
}
```

It queues the task on the context's route however full that route is: refusing it would not undo what happened, only
leave what the route keeps out of step with it, and a timer due once passes the limits for the same reason. Only a
runtime shut down refuses it. It is not for requests: what a client can send again goes through `execute`, whose
refusals are what keeps a route from filling without bound, while what comes through `handOn` is bounded by what
causes it, as a connection closes once.

## Domains, executors and route keys

Register one executor per domain with `domain(id, executor)`. Business code chooses the route keys.

**Executors**

Choose an executor from `RouteExecutors` for each domain at startup. Both built-in executors accept the same
business code and start each task with a clear interrupt status. Use the route key and context for business
state. A task has no guarantee of getting the same Java thread as the previous task on its route.

Threads created by the runtime, its built-in executors and `GameTimer` start with the system class loader as
their context class loader and no inherited `InheritableThreadLocal` values. Workers can run several tasks,
so clear any thread-local values your code sets before the task ends.

- `virtualThreads()` runs each busy key on its own virtual thread. A blocking task holds up only its key. The first
  task runs directly. Each key gets a single waiting queue only when more tasks arrive while it is busy.
  The defaults are 4096 waiting tasks per key and 60 seconds of idle time. Change them with
  `virtualThreads(maxPendingPerKey, idleTimeout)`.
  A periodic sweep removes the cached key and its queue after the key has stayed idle for at least that long since
  its last task finished. Both overloads allow any number of keys, so memory use grows with the number of distinct
  keys used recently.
  Use `virtualThreads(maxPendingPerKey, idleTimeout, maxKeys)` to bound cached keys, for example when clients choose
  the keys. Idle keys count toward this limit. At capacity, new keys are refused and existing keys still accept
  tasks up to their own waiting limit. Both limits use `ROUTE_EXECUTOR_OVERLOADED`. Handed-on work bypasses both.
- `striped(threads)` assigns each key to one fixed platform thread. Multiplicative hashing spreads even a batch of
  IDs with identical low bits, such as IDs from one server in one tick. The thread index is internal and may change
  between versions. A blocking task holds up every key on its thread. `striped(threads, maxPendingPerThread)`
  allows 65 536 waiting per thread by default. Submissions share one FIFO per thread, including `handOn` tasks
  that bypass the waiting limit. Producers reserve slots in arrays of 1 024. Each worker runs up to 64 ready
  tasks at a time without waiting to fill a batch. When the queue empties, the worker spins briefly before
  parking. Repeated quick wakeups gradually increase the spin limit. A long wait resets it.
- A custom `RouteExecutor` implements `execute`, `shutdown` and `awaitTermination`. If it refuses tasks for load,
  implement `handOn` to bypass that limit. To keep cross-domain handoffs working during shutdown, implement
  `pending()` with the live number of running and queued tasks. The default returns zero, so the runtime can
  shut down other domains while this executor is still busy. For [backlog metrics](#metrics), also implement
  `maxPending()`. If the executor counts completed tasks, return a `LongSupplier` from `completedTasks()`.

Use virtual threads when tasks can block on database calls. For short CPU work, measure striped threads with the
actual key distribution. Compare worker counts with network traffic running, since idle workers can compete
with the event loops for CPU. Both executors serialize one key. Size the waiting limit for the delay the domain can
tolerate. For example, 100 tasks ahead taking 1 ms each already add 100 ms. Check `tasks.pending`,
`routes.max_pending` and `tasks.refused` under bursts. Work handed on can exceed the limit.

**Route keys**

The application declares which domains may use the source's business id with
`businessIdDomains(List.of(PLAYER))`. Every listed domain needs an executor by build time.
Dispatcher, EventBus and HttpRoutes choose one rule when registering a handler, in this order.

1. A member named by `@HandleMethod`, `@EventMethod` or `@HttpMethod` supplies the key.
2. A nonzero `long` constant on `@Domain` supplies a fixed key. A method's `@Domain` replaces the class annotation.
3. Dispatcher and EventBus may use the source's `businessId` in a domain listed in `businessIdDomains`.

Registration fails if none applies. Zero on `@Domain` leaves the key unspecified. A selected member or business id
that yields zero or null fails routing without trying a lower priority rule. Dispatcher answers `INVALID_ROUTE_KEY`
and HttpRoutes answers 400 for this or an `IllegalArgumentException` from a getter. Other runtime exceptions from
a getter are logged and answered with `RUNTIME_EXECUTION_ERROR` or HTTP 500. No task starts in either case.

```java
@Domain(value = WORLD, routeKey = 1)
class Rankings {
    @HandleMethod HandleResult overall(Overall request) { ... }
    @HandleMethod(routeKey = "rankType") HandleResult ranking(Ranking request) { ... }
}
```

The overall ranking runs on key 1. A ranking by type uses the request's `rankType`.
Choose keys so all tasks touching the same state share one route. On different routes they may run concurrently.

A member can be a no-argument method, its JavaBean or protobuf getter, or a field, in that order.
For `guildId`, registration checks `guildId()`, `getGuildId()` and then the `guildId` field on each class,
starting with the message class and moving up its superclasses. The member must have type `byte`, `short`,
`int`, `long`, `char` or a matching wrapper. Registration compiles the reader to a method handle and rejects
missing or invalid members.

Routing preserves the source's business identity. A guild handler acting for a player still sees that player's
`businessType` and `businessId`. HTTP requests and events published outside a game task have no acting player.
Give their handlers a member or a fixed key.

When migrating, use `domain(id, executor)` and move fixed keys onto the handler class or method. Declare domains that
use business ids separately. For a computed key, expose a no-argument method on the message. Custom entries can
supply an explicit context to `runtime.execute`. Annotated entries use `AnnotatedMethod.route(source, message)`.

## Handlers: annotated, registered in batches

At startup, pass the objects that declare annotated methods to `register`. The builders for `Dispatcher`,
`EventBus` and `HttpRoutes` add each batch only after the entire batch passes validation. If a call fails,
earlier batches stay in place. Correct the failed batch and retry just that batch on the same builder.
The registrations in each built instance are fixed.

| Annotation | Called for | Entry |
| --- | --- | --- |
| `@Domain(id)` | Selects a domain and an optional fixed `routeKey` on a class or method | |
| `@HandleMethod` | Messages | `Dispatcher` |
| `@EventMethod` | Events | `EventBus` |
| `@HttpMethod(path)` | HTTP requests, POST unless `method` says otherwise | `HttpRoutes` |
| `@Cron(domain, routeKey, value)` | Calendar times, see [Cron](#cron). A fixed nonzero key is required. | `GameTimer` |

A handler usually takes just the message. `@HandleMethod` and `@EventMethod` match its exact runtime class.
Registration accepts concrete classes and arrays, and rejects primitives, interfaces and abstract classes.
Use `Integer` for an integer message. Annotate a generic handler's concrete override to register its specific message
type. The compiler's bridge method and the overridden superclass method add no extra registration.
HTTP matches by verb and path,
so a codec can supply a boxed value for a primitive parameter. A handler that reads its context or answers
later takes the context before the message.
A `@HandleMethod` returns a `HandleResult`, or is void when it answers later through its context. An `@HttpMethod`
returns an `HttpResult`, any type of its own that the codec writes, or a `FullHttpResponse`, or is void likewise. Only a
void method answers later: null from one with a return type is a bug, answered with `RUNTIME_EXECUTION_ERROR` and
handed to the error handler.
Methods are compiled to method handles at registration, so calls use no reflection. Registration throws
`IllegalArgumentException` for a missing `@Domain`, wrong parameters, a `@HandleMethod` that returns anything else, a
`routeKey` its message lacks, two handlers for one message, or a context type the entry cannot give.

## Dispatcher: player requests and other messages

The Dispatcher does not know any packet format. The application decodes its own packets and hands each message
over with the context it comes from and a callback that answers in its own format.

```java
@Domain(PLAYER)
class Shop {
    @HandleMethod HandleResult prices(AskPrices ask) {                  // the usual form: the message in, its answer out
        return HandleResult.ok(catalog.prices(ask.category()));
    }
    @HandleMethod HandleResult sell(HandleContext context, Sell sell) { // the context, when the logic needs whom it acts for
        return market.sell(context.businessId(), sell.item());
    }
    @HandleMethod void rank(HandleContext context, AskRank ask) {       // or to answer later, from any thread
        ranks.query(context.businessId(), rank -> context.reply(rank));
    }
}

class Market {
    HandleResult sell(long roleId, int item) {
        if (!bags.remove(roleId, item)) return HandleResult.fail(NOT_ENOUGH_ITEMS, String.valueOf(item));
        return HandleResult.ok(new SellResult(item, wallets.add(roleId, prices.of(item))));
    }
}

Dispatcher dispatcher = Dispatcher.builder(runtime).register(List.of(new Shop(), new Accounts())).build();
```

A gateway the application writes itself: a session per connection, its own packets, the Dispatcher only to run
them.

```java
record Session(Connection connection, long roleId) {}                 // the application's own, no Context

class Gateway implements ConnectionHandler {
    public void onActive(Connection connection) { connection.set(SESSION, new Session(connection, 0)); }
    public void onRead(Connection connection, Object message) {
        Packet packet = (Packet) message;
        dispatcher.dispatch(context(connection.get(SESSION), packet), packet.body(), result -> {
            if (result.data() instanceof LoginOk ok) connection.set(SESSION, new Session(connection, ok.roleId()));
            connection.write(new Packet(packet.seq(), result.code(), result.args(), result.data()));
        });
    }
    public void onInActive(Connection connection) {
        Session session = connection.get(SESSION);
        if (session.roleId() != 0)
            dispatcher.runtime().handOn(context(session, null), player -> players.leave(player.businessId()));
    }
    public void onException(Connection connection, Throwable cause) { connection.close(); }

    /** Whom a message acts for, the session's role on its own route, with what the packet carries along. */
    private static GameContext context(Session session, Packet packet) {
        long role = session.roleId();
        Metadata metadata = packet == null ? Metadata.empty() : packet.metadata();
        return role == 0 ? new GameContext(LOGIN, 0, (byte) 0, 0, metadata) : new GameContext(PLAYER, role, ROLE, role, metadata);
    }
}
```

- The source is the context a message comes in with, which the entry builds for each message: who acts, such as
  the role a connection is logged in as, and the message's metadata, such as a trace id. The handler gives the domain,
  and the handler's routing rule determines the key. A session is the application's own and stays out
  of the runtime; the entry binds a role to it, on the answer to a login say.
- The answer goes back through the callback, which holds the way back (the connection, the packet's sequence
  number), so a context needs no connection, also for an answer given later from another thread. Pushing to a
  player outside a request, from a timer or another player's route, goes through the application's own map of roles
  to sessions, kept by its gateway.
- The callback is called at most once, on whichever thread answers, and must not block. Leave it out for a one-way
  message.
- It receives a `HandleResult` for every outcome, `code`, `data` and `args`: `SUCCESS` with the result, or a failure's
  code with its args as they are, an empty array when it gave none, as the framework's own failures do. Where they
  go in the packet is the application's, a failure's body for instance.
- A handler fails by returning `HandleResult.fail(code, args...)`, and the logic below it hands that up as it hands up
  its results. An exception is a bug, not a failure: it answers `RUNTIME_EXECUTION_ERROR` and goes to the error handler.
- Failures: `HANDLER_NOT_FOUND`, `INVALID_ROUTE_KEY`, the runtime's refusal (`RUNTIME_CLOSED`,
  `ROUTE_EXECUTOR_OVERLOADED`), and `RUNTIME_EXECUTION_ERROR` for unexpected routing or handler exceptions.
- A complete, runnable example: `src/test/java/cn/managame/runtime/dispatch/PlayerGatewayExampleTest.java`.
- Every entry that hands messages to the same Dispatcher shares its handlers.

## Interceptors

There are two, for two different jobs:

| Interceptor | Runs around | Is given | Is for |
| --- | --- | --- | --- |
| `HandleInterceptor`, of a Dispatcher | each `@HandleMethod`, once for a message | the context, the handler's `Method`, the message | what is about a request: a login check, a feature switched off while it is fixed, a limit by kind of message |
| `TaskInterceptor`, of the runtime | every task: a handler, an event, an HTTP endpoint, a timer, and what continues a request later | the context | what is about every task: a trace id in the logging context, `context.put`, saving what a task changed |

A request is checked in a `HandleInterceptor`: it knows which handler and which message, and it does not run again for
the task that continues the request, which a check that changed its mind meanwhile would refuse half done.

### Around handlers

```java
class FeatureSwitch implements HandleInterceptor {        // a feature that misbehaves is closed while the server runs
    private final Set<Class<?>> closed = ConcurrentHashMap.newKeySet();

    public boolean before(HandleContext context, Method handler, Object message) {
        if (!closed.contains(handler.getDeclaringClass())) return true;
        context.fail(FEATURE_CLOSED);
        return false;                                     // the handler does not run
    }
}

class LoginCheck implements HandleInterceptor {           // only the login domain's handlers run before login
    public boolean before(HandleContext context, Method handler, Object message) {
        if (context.domain() == LOGIN || context.businessId() != 0) return true;
        context.fail(NOT_LOGGED_IN);
        return false;
    }
}

Dispatcher dispatcher = Dispatcher.builder(runtime)
        .intercept(List.of(new LoginCheck(), new FeatureSwitch()))
        .register(handlers)
        .build();
```

- It runs once for each message, right around the handler, on the handler's route and thread, inside the runtime's
  `TaskInterceptor`s. So it may read what the route owns, such as the player's level.
- `handler` is the handler's `java.lang.reflect.Method`: its class, its name, and the annotations the application put
  on either, such as a `@Feature("shop")` of its own to switch features by name. `message` is what the handler will
  be given.
- It serves every entry that dispatches to the Dispatcher, a client gateway and an entry for other servers alike, so
  a check is written once.
- It does not run for a task that continues the request, an event or a timer, nor for a message that never reaches a
  handler: one with no handler, one that cannot be routed, one the runtime refuses.
- Routing happens before `LoginCheck`. If a handler routes by `businessId` and the session has none, check login
  at the gateway before dispatch to return a specific login error. Otherwise the zero key gives `INVALID_ROUTE_KEY`.
- `before` runs in the order interceptors were added, then the handler, then `after` in reverse order, for each
  interceptor whose `before` returned true. A `before` that returns false keeps the handler and the later `before`s
  from running, and nothing reaches the error handler, since a refusal is no error. The interceptor answers the
  request it refuses, or else it fails with `RUNTIME_EXECUTION_ERROR`, since a request is always answered.
- `after` receives what the handler threw, or a later `before`, or null. An answer the handler returned is already on
  its way; a void handler may answer later still.
- An exception from `before` or `after` is handled as one from the handler: the request fails with
  `RUNTIME_EXECUTION_ERROR`, unless it was answered already, and the exception goes to the error handler.
- With none added the Dispatcher calls handlers as they are (`DispatchThroughputBenchmark.dispatchIntercepted`
  measures one that does nothing).

### Around every task

A `TaskInterceptor` runs before and after every task of the runtime, whichever entry gave it: a Dispatcher's
handler, an event, an HTTP endpoint, a timer or a Cron, or work continued on a route with `runtime.execute`, which
is a task of its own. It runs on the task's route and thread, with `Context.current()` the task's context. Each
interceptor sees every task and decides for itself, by its domain or the kind of its context:

```java
class Trace implements TaskInterceptor {                  // every task has a trace id, whichever entry it came through
    public boolean before(Context context) {
        if (!context.metadata().contains(TRACE)) context.put(TRACE, newTraceId());
        return true;
    }
}

class SavePlayer implements TaskInterceptor {             // whatever changed the player: a request, a timer, an event
    public void after(Context context, Throwable failure) {
        if (context.domain() == PLAYER && failure == null) players.get(context.routeKey()).saveIfDirty();
    }
}

GameRuntime runtime = GameRuntime.builder()
        .domain(PLAYER, RouteExecutors.virtualThreads())
        .domain(LOGIN, RouteExecutors.virtualThreads())
        .businessIdDomains(List.of(PLAYER))
        .intercept(List.of(new Trace(), new SavePlayer()))
        .build();
```

- `before` runs in the order interceptors were added, then the task, then `after` in reverse order. Only an
  interceptor whose `before` returned true has its `after` run, so what a `before` sets up, such as a trace id in the
  logging context, an `after` always takes down. Every `after` runs even when one throws.
- A `before` that returns false refuses the task: it and the later `before`s do not run, and nothing reaches the error
  handler, since a refusal is no error. The interceptor answers a request it refuses, or else it fails with
  `RUNTIME_EXECUTION_ERROR`, since a request is always answered. It sees no handler and no message, and it also runs
  for what continues a request, for events and for timers, which have no one to answer: what refuses a request by
  what it asks belongs in a `HandleInterceptor`.
- `after` receives what the task threw, or a later `before`, or null, as when a later `before` refused the task. An
  answer the task gave while it ran is already on its way.
- What a `before` puts in the context with `context.put(key, value)`, as `Trace` does, is read from
  `context.metadata()` by the later interceptors, by the task, and by what the task starts from then on, which takes
  the context's metadata as it starts: an event, a timer, a call to another process. It is the one place that
  reaches every entry: a message's source, an HTTP request and a Cron come with whatever metadata they have, often
  none.
- Each message, event and HTTP request has a context of its own, and so has each firing of a periodic or cron timer
  set with a `GameContext`, which runs with a copy of it; a task that continues a request runs with the request's
  context and finds what was put before. A context object the application keeps and runs task after task with keeps
  what was put in it. `put` is for the task's own thread.
- An exception from `before` or `after` is handled as one from the task: a request fails with
  `RUNTIME_EXECUTION_ERROR`, unless it was answered already, and the exception goes to the error handler. A `before`
  that throws also keeps the task and the later `before`s from running.
- With none added the runtime runs tasks as they are; each one added costs a task its two calls
  (`ExecuteThroughputBenchmark.executeIntercepted` measures one that does nothing).

## Events

```java
record LevelUp(long playerId, long guildId, int level) {}   // only data: it knows no domain

@Domain(PLAYER)
class Quests {
    @EventMethod(routeKey = "playerId")
    void onLevelUp(LevelUp event) { ... }
}
@Domain(GUILD)
class GuildLog {
    @EventMethod(routeKey = "guildId")
    void onLevelUp(LevelUp event) { ... }
}

EventBus events = EventBus.builder(runtime).register(List.of(new Quests(), new GuildLog())).build();
events.publish(new LevelUp(1001, 7, 10));
```

The same call works inside and outside a task. The bus submits directly to `(PLAYER, 1001)` and `(GUILD, 7)`.
The event identifies the targets. Inside a task, `Context.current().businessId()` in either subscriber still
identifies the publisher. Outside a task the publisher has no business identity, so that id is zero.

- Each subscriber runs as a separate task. On the publishing route it runs after the publisher finishes.
  Other routes may run concurrently with the publisher. Each route receives events in publication order.
  Subscribers share the event object, so prefer immutable events.
- Subscribers inherit the publishing task's metadata. A publication outside a task starts with empty metadata.
- The bus submits tasks in registration order for subscribers of the exact event class. If routing or submission
  fails, it still tries the remaining subscribers, then throws the first failure. Later failures are suppressed
  on it unless they are the same exception instance as the first.
- A context parameter is a `GameContext` (or `Context`).

## Timers

```java
GameTimer timer = new GameTimer(runtime);    // 10 ms tick; new GameTimer(runtime, tick) to change it

// In a task: on the current route, with a plain copy of its context
Scheduled expiry = timer.after(Duration.ofSeconds(30), context -> buffs.expire(context.businessId()));
timer.at(building.finishMillis(), context -> building.complete());
// Anywhere: with a context of your own
timer.every(GameContext.of(WORLD, 1), Duration.ofMinutes(1), context -> world.tick());

expiry.cancel();
timer.close();
```

- `after`, `at`, `every` and `cron` reject an unregistered domain or a zero key with `IllegalArgumentException` before scheduling.
- Netty's `HashedWheelTimer` checks for due timers once per tick. Many timers due together or a busy route can
  delay the start of the task beyond one tick.
- The wheel's thread only hands due tasks to the runtime; business logic runs on the route like any other task.
- All deadlines follow [game time](#game-time). `after` adds a duration to the current game time.
  `at` takes an absolute deadline in epoch milliseconds, useful for restoring an expiry from storage.
  A past deadline is scheduled for the next tick. Neither method runs the task on the calling thread.
- `every` fires first after one period and keeps the original schedule. A late wheel attempts one firing and
  skips to the first future period. For a 100 ms period, waking at 350 ms for the 100 ms firing skips 200 and
  300 ms and schedules 400 ms. A firing is also skipped if the previous one is unfinished or the runtime
  refuses it for load. Use elapsed time for ticks. Each wheel warns at most once every five seconds and logs
  details at DEBUG. The timer stops when the runtime shuts down.
- Each firing of `every` or `cron` set with a `GameContext` runs with a copy of it: a firing is a task of its own, so
  what one puts in its context, such as a trace id an interceptor gives it, is not the next one's.
- The runtime accepts `after` and `at` even on a full route. A one-shot timer is lost if it comes due after shutdown.
- A firing refused by a task interceptor calls `GameTask.refused` on its route. If the runtime refuses submission,
  the callback runs on the timer thread and must only do non-blocking cleanup. A periodic timer can fire again.
  Cancellation, overlap and periods missed by the wheel call neither `run` nor `refused`.
- `GameTimer.close()` cancels pending deadlines and releases the wheel. A firing already handed to the runtime
  may still run. Timers set after close come back cancelled and never fire. Calling `close()` on that timer's
  wheel thread throws `IllegalStateException` and leaves the timer open for another thread to close.
- A cancelled or completed `Scheduled` drops its Netty timeout so the handle cannot keep other tasks alive
  through the stopped wheel.
- A timer cancelled on its own route does not run afterwards. A firing cancelled while queued also skips task
  interceptors, so a cancelled timeout cannot answer its request through an interceptor. From another thread,
  a firing may be beginning as `cancel` returns.

### Timers by key

Business code cancels a timer by what it is for, and a player's all at once, without keeping a `Scheduled` for each:

```java
record BuffExpiry(int buffId) {}                                              // a key: a record or a string

// Kept where the application keeps the player's state in memory, made when the player comes online
TimerGroup timers = timer.group();

// In the player's tasks: with a plain copy of the task's context
timers.after(new BuffExpiry(buffId), buff.duration(), context -> buffs.expire(buffId));   // set again, it starts anew
timers.every("regen", Duration.ofSeconds(5), context -> player.regenerate());
timers.at("vip", player.vipUntilMillis(), context -> player.expireVip());
// Or with a context of your own, on the task's route
timers.after(GameContext.of(PLAYER, playerId, PLAYER_ID, playerId), "offline", Duration.ofMinutes(5), context -> player.unload());
timers.cancel(new BuffExpiry(buffId));                                        // the buff was dispelled
timers.cancelAll();                                                           // the player logs out
```

- `after`, `at`, `every` and `cron` take an extra key in a group. Each registration takes the current task's
  context or an explicit one on the same route. The group itself keeps no context.
- A key names one timer. Setting it again cancels the one it named, so renewing a buff is setting its timer. A timer
  due once leaves the group before its task runs or an interceptor refusal reaches the task on its route.
  Either callback may set the same key again.
- The application keeps the group, as it keeps its connections: with the route's state in memory, such as its object
  for a player online or an open dungeon. `GameTimer` keeps no groups, so one that is dropped costs nothing once its
  timers are cancelled.
- Use the group on its own route. Calling its methods outside a task throws `IllegalStateException`, and passing
  a context for a different route throws `IllegalArgumentException`. A timer cancelled or replaced on its route
  cannot run afterwards.
- Prefer `timers.cancel(key)` on that route. The returned `Scheduled` can also be cancelled from another thread.
  A successful cancellation removes only that timer from the group, even if another timer now has the same key.
  A firing may already be starting when cancelled from another thread.

### Cron

```java
class DailyJobs {
    @Cron(domain = WORLD, routeKey = 1, value = "0 0 5 * * *")                    // 05:00:00 every day
    void resetDaily() { world.resetDaily(); }

    @Cron(domain = GUILD, routeKey = 7, value = "0 0 20 * * SAT")
    void openWar(GameContext context) { war.open(); }
}

List<Scheduled> jobs = timer.register(List.of(new DailyJobs()));                 // schedules every @Cron method
timer.cron(GameContext.of(WORLD, 1), activity.cron(), context -> activity.open()); // the same from code, e.g. from config
```

- Six fields: second, minute, hour, day of month, month, day of week. Each is `*`, a value, a range `a-b`, a list
  `a,b` or a step (`*/15`, `5/20`, `9-17/2`); months may be `JAN`–`DEC` and days of week `SUN`–`SAT` or `0`–`7`
  (0 and 7 are both Sunday); `?` is the same as `*`. When both day fields name days, a day matching either fires, as
  in Unix cron. `L`, `W` and `#` are not supported.
- The method takes nothing or its `GameContext`, `GameContext.of(domain, routeKey)`, and what it returns is ignored.
  When migrating an older `@Cron`, specify the nonzero key of the route that owns the scheduled work.
  A zero key, a wrong method, a bad expression or an unregistered domain makes `register` throw
  `IllegalArgumentException`, and nothing is scheduled.
- `cron` and `@Cron` use the [game clock and zone](#game-time). Advancing from 04:00 to 06:00 in the same
  zone triggers a 05:00 job once, even if the jump spans several days. Changing zones finds the next match
  in the new zone. Daylight saving gaps are skipped and a repeated local time fires once. Times while the
  process was down are not made up. Overlap and refusal follow the same rules as `every`.

## HTTP

```java
record SendMail(long roleId, String title, String text) {}
record GuildNotice(long guildId, String text) {}

@Domain(PLAYER)
class PlayerAdmin {
    @HttpMethod(value = "/mail", routeKey = "roleId") String mail(SendMail mail) {          // POST; the body is the argument
        mails.send(mail.roleId(), mail);
        return "ok";
    }
}

@Domain(GUILD)
class GuildAdmin {
    @HttpMethod(value = "/notice", routeKey = "guildId")     // runs on GUILD:guildId, read from the body
    String notice(GuildNotice notice) {
        guilds.get(notice.guildId()).post(notice.text());
        return "ok";
    }
}

HttpRoutes routes = HttpRoutes.builder(runtime)
        .codec(new JsonCodec())
        .register(List.of(new PlayerAdmin(), new GuildAdmin()))
        .build();
NetworkServer.start(8080, HttpInitializer.http().contextPath("/admin").handler(routes).build());
```

- An endpoint's one parameter is its argument, which the codec reads from the request, normally from the body.
  Paths match exactly below the listener's context path, and the method is POST unless `method` says otherwise,
  for example `@HttpMethod(value = "/status", method = "GET")`.
- The argument is the message `routeKey` reads, so `@HttpMethod(value = "/notice", routeKey = "guildId")` routes by
  that member of the body. For a fixed key use `@Domain(value = WORLD, routeKey = 1)`.
- Endpoints rarely need their context. When one does, `HttpRequestContext.current()` returns it, or the endpoint
  declares it first: `(HttpRequestContext context, SendMail mail)`. It gives `request()` for headers and query
  (readable until the endpoint returns), `remoteAddress()`, and `reply` / `fail` to answer later.
- Each HTTP request starts with its own empty source context. Its `businessType` and `businessId` are 0.
  Registration requires a member on `@HttpMethod` or a fixed key on `@Domain` even in a business id domain.
  The endpoint reads whom it is about from its argument.
  A codec may fill the argument from the query as well as the body, since it is given the whole request.
- Statuses: unknown path 404; another method 405 with `Allow`; an argument the codec cannot read 400, as is an
  `IllegalArgumentException` from the routing; a refused task (shut down, overloaded) 503; an endpoint that throws 500.
- Helpers: `HttpRequests.query`, `longQuery`, `text`.

**Results.** What an endpoint returns is its answer, of whichever type suits it:

```java
@HttpMethod(value = "/mail", routeKey = "roleId") HttpResult mail(SendMail mail) { return HttpResult.ok(mails.send(mail)); }    // the API's common shape
@HttpMethod(value = "/pay/notify", routeKey = "roleId") PayAck payNotify(PayNotice notice) { return new PayAck("SUCCESS"); }    // the shape the other side fixes
@Domain(value = WORLD, routeKey = 1)
@HttpMethod(value = "/export", method = "GET") FullHttpResponse export(FullHttpRequest request) { ... }   // its own status and headers
```

- `HttpResult` has `code`, `data` and `msg`, the text for whoever called, with `HttpResult.ok(data)` and
  `HttpResult.fail(code, msg)`. It goes through the codec like any other result, so a JSON library writes it as
  `{code, data, msg}` as it is.
- A failure goes to the codec's `encodeFailure` whatever the endpoint returns: a refused task, an exception, `fail` on
  the context. An endpoint that answers its failures in its own type returns that type. A refused task never reaches
  the endpoint, so it stays in the codec's shape.

**Codec.** An `HttpCodec` reads arguments and writes results and failures. An endpoint taking a `FullHttpRequest`
gets the request itself and a `FullHttpResponse` result is sent as is: neither goes through the codec, whichever it
is. `HttpCodec.basic()`, the default, reads a `String` parameter as the UTF-8 body and `byte[]` as its bytes, and
writes text as UTF-8 `text/plain`, `byte[]` / `ByteBuf` as `application/octet-stream`, and an `HttpResult` as its
data on success. On failure the basic codec writes `msg` as text and releases its reference to any discarded
reference-counted data such as a `ByteBuf`. The basic codec also releases unsupported reference-counted results
before reporting an encoding failure. Return a `FullHttpResponse` directly, outside `HttpResult`.
With this codec, `build()` rejects unsupported argument types.
For JSON, the application can implement the codec with its own library.

```java
class JsonCodec implements HttpCodec {
    private final ObjectMapper mapper = new ObjectMapper();

    public Object decode(FullHttpRequest request, Type type) throws IOException {
        return mapper.readValue(new ByteBufInputStream(request.content()), mapper.constructType(type));
    }

    public FullHttpResponse encode(Object result) throws IOException {
        // Strings and numbers are JSON too ("ok" as the quoted "ok"), so clients always parse JSON; for plain text:
        // if (result instanceof CharSequence || result instanceof byte[]) return HttpCodec.basic().encode(result);
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                Unpooled.wrappedBuffer(mapper.writeValueAsBytes(result)));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        return response;
    }
}
```

Decoding runs on the connection's EventLoop before the endpoint is called. The codec must return a final response.
If `encode` throws, returns null or returns a 1xx response, the runtime calls `encodeFailure` with
`RUNTIME_EXECUTION_ERROR`. If `encodeFailure` does any of those, the runtime sends an empty 500 response.
The runtime releases discarded 1xx responses.

Only the first `reply` or `fail` may encode an answer, even across threads. If an interceptor answers and
returns false, the runtime skips the default failure response. Duplicate answers return false and release
any reference-counted response or payload handed to them.

By default `encodeFailure(errorCode, args)` answers 503 for a refused task and 500 otherwise, with the code as
text. Override it to format the failure using the game's messages.

```java
public FullHttpResponse encodeFailure(int errorCode, String[] args) throws IOException {
    return encode(HttpResult.fail(errorCode, messages.format(errorCode, args)));
}
```

## Errors and shutdown

- `execute` throws `GameRuntimeException` with `RUNTIME_CLOSED` after shutdown or `ROUTE_EXECUTOR_OVERLOADED` when
  the domain's executor is full, and the task never runs; a request is first failed with that code. An unregistered
  domain or a zero destination key throws `IllegalArgumentException`.
- A task that will not run has its `refused(context)` called instead of `run`: when an interceptor refused it or threw
  before it, or when the runtime did not accept it. A task that holds something, as the one `HttpRoutes` gives the
  runtime holds the request's buffer, gives it back at the end of `run` and in `refused`. If cleanup throws during
  submission, the caller still receives the original refusal and can inspect `getSuppressed()` for the cleanup failure.
  When `Dispatcher`, `HttpRoutes` or `GameTimer` handles a refusal, it logs any failure to answer or clean up
  at ERROR. The refusal itself does not trigger an ERROR log.
- What a task throws goes to the error handler, which logs by default (`builder.errorHandler((context, cause) -> ...)`).
  When a task throws, its automatic failure reply and the error handler run on the worker after the task context is unbound.
  Calling `close()` there throws `IllegalStateException`. Use `shutdown()` and wait from another thread.
  If the error handler throws or a counter update fails, the runtime logs the failure and continues processing
  the route. A failed counter update does not prevent a reply.
- Limits and shutdown are for what comes in from outside. `execute` called from a game task is never refused for load
  or shutdown, so what was accepted finishes what it began. What a task began outside the runtime comes back through
  its `continuation()`, which no load refuses either: a route goes past its limit by no more than the results on their
  way to it, and only a runtime shut down refuses one, with `RUNTIME_CLOSED`. Any other caller is an entry, and its
  task may be refused, unless it is handed on with `handOn`, for what already happened and has no second try, which
  only a runtime shut down refuses too. A task that hands work to itself without end passes every limit too; `routes.max_pending` shows it.
- `shutdown()` refuses tasks from outside and returns without waiting for tasks to finish. Concurrent calls start
  shutdown only once. Accepted tasks still run and may hand work on, and the
  executors shut down once no domain has work left. `awaitTermination(timeout)` waits for that, and `close()` does both.
  A game task or its failure callback may call `shutdown()` and check `isTerminated()` or `awaitTermination(Duration.ZERO)`.
  Calling `close()` or waiting with a positive timeout after shutdown throws `IllegalStateException` there.
  Close the entries (servers, RPC, timers and the like) before the runtime, so what RPC callbacks bring back
  comes in while the runtime still takes it.
- During shutdown the runtime checks each domain's live queues. Built-in executors stop scanning at the first
  unfinished task. Custom executors supply `pending()`. The runtime sends continuations, explicit handoffs and work
  submitted by a game task directly to `RouteExecutor.handOn`. Once the executor itself shuts down, both `execute`
  and `handOn` refuse new tasks even for an existing key. Already accepted tasks finish.

### Integrating an external asynchronous client

Have the client adapter return callbacks to the original route so business handlers can use the results directly.
If the client already does this, pass the callback through without queuing it again.

The adapter captures the original context with `runtime.continuation()` in the game task starting the call.
Outside a game task this throws `IllegalStateException`. When a result arrives on an external thread, the adapter
uses `Continuation.execute(task)` to queue the task on the original route. This works for success, failure and
multiple results. If the client releases a buffer when its callback returns, decode the result before queuing it.
Calling `runtime.execute` from an external thread counts as a new entry and can be refused when the route is full.

## Game time

`GameTime` is the process's one business clock and time zone, where business code reads the time:
`currentTimeMillis()`, `now()` (the date and time in the game's zone), `zone()` and `clock()`. The zone is set here
once, the system's by default:

```java
GameTime.setZone(ZoneId.of("Asia/Shanghai"));   // once at startup: dates and cron times are read in it
GameTime.advance(Duration.ofDays(1));           // move the game forward one day
GameTime.advance(Duration.ofHours(-2));         // move back two hours from there
GameTime.resetClock();                           // back to the system clock, keeping the zone
```

`setClock` replaces the clock and its zone, clearing earlier shifts. For deterministic tests, install
`Clock.fixed(instant, GameTime.zone())` and call `advance` to step it. Future deadlines on that fixed clock
wait for a clock notification without polling. A running clock keeps running.
`resetClock` clears all shifts and restores real time in the game's current zone.

- `advance(Duration.ZERO)` and setting the current zone again leave pending deadlines alone.
- Changes through `GameTime` take effect for readers immediately. Each wheel revisits its pending deadlines
  asynchronously using the latest clock. Rapid changes can coalesce. Wait for the expected task before
  resetting time in a test. A change does not recall work already handed to the runtime.
- Advancing past a deadline schedules a one-shot once. Periodic and cron tasks attempt at most one firing
  per jump and resume at the next future time. Rewinding leaves the next deadline in place, so the same
  registration does not replay past firings. This guarantee ends when a timer is cancelled or replaced.
- Use the `GameTime` setters to signal a change, including after changing a custom clock in place.
  Close each `GameTimer` to detach it from clock changes. Network timeouts, task timing and warning
  limits continue to measure real elapsed time.

## Logging

Through `System.Logger`, so any backend can take it; see the workspace README.

| Logger | Logs |
| --- | --- |
| `cn.managame.runtime` | INFO logs startup, shutdown and close. DEBUG shows refused tasks and retired idle queues. WARNING reports long waits with `slowQueue` and long executions with `slowTask`. The default error handler logs failed tasks at ERROR. |
| `cn.managame.runtime.dispatch` | INFO reports handlers and interceptors. DEBUG lists handler mappings, rejections and interceptor refusals. ERROR reports unexpected routing and submission failures. |
| `cn.managame.runtime.event` | INFO: the event bus's subscribers. DEBUG: each event's subscribers. |
| `cn.managame.runtime.http` | INFO: the HTTP endpoints. DEBUG: each endpoint, each bad request. ERROR: a request that could not run or be answered. |
| `cn.managame.runtime.timer` | INFO records scheduled `@Cron` methods. DEBUG includes individual skips and refusals with route keys. Each wheel logs at most one WARNING every five seconds for these events. Failed firings log at ERROR. |

## Metrics

`GameRuntime.builder().metrics(metrics)` reports through common's `Metrics` and defaults to `Metrics.noop()`.
Each domain registers six meters at startup, all tagged only with `domain`. Metrics read no clock on the task path.
For striped domains the backend sums the workers' queue positions at collection time. Each position advances
after the task finishes.
Successful tasks on these domains perform no metric updates. For virtual threads and custom executors without
a completion reader, the runtime increments one counter per completed task.

| Metric | Kind | Meaning |
| --- | --- | --- |
| `managame.runtime.tasks.executed` | counter | Tasks finished in this domain, including tasks that threw or were stopped by an interceptor |
| `managame.runtime.tasks.failed` | counter | Tasks whose execution or interceptors threw. Business failure codes do not count |
| `managame.runtime.tasks.refused` | counter | Submissions refused for overload or shutdown. These do not count as executions |
| `managame.runtime.timer.skipped` | counter | Overlapping firings skipped and whole periods missed by the wheel. Refused submissions count in `tasks.refused` |
| `managame.runtime.tasks.pending` | gauge | Tasks running or waiting in this domain |
| `managame.runtime.routes.max_pending` | gauge | The largest number of pending tasks on one route key, or one thread in a striped domain |

One request can run several tasks. A player request that visits the guild domain and handles the result on
the player's route counts twice in the player domain and once in the guild domain. Gauges read the executor
only when collected. On built-in executors, reading one pending gauge scans the queues and computes both
values. The other gauge can reuse the result once within 10 ms of the scan finishing, in either order.
Reading the same gauge again starts a fresh scan. Direct executor queries and shutdown always read live state.
`close()` attempts to remove both gauges and any executor-backed counter for every domain. If registration
fails, the runtime closes the meters already registered, including those of the unfinished domain.
The first failure reaches the caller with later cleanup failures in `getSuppressed()`.
The refusal code distinguishes overload from shutdown.

### Queue and execution warnings

Both settings are optional, require a positive duration and work independently without a metrics backend.
With both disabled, the runtime reads no clock for task timing.

```java
GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads())
        .slowQueue(Duration.ofMillis(200)).slowTask(Duration.ofMillis(100)).build();
```

`slowQueue` measures submission to start. A wait of at least 200 ms here triggers a warning before execution,
at most once per domain every five seconds. `slowTask` also reads the clock at completion and warns for
every task that runs for at least 100 ms. Both warnings include the route and business identity.

```
WARNING Slow queue; domain=3, routeKey=88, businessType=1, businessId=10001, wait=240ms
WARNING Slow task; domain=3, routeKey=88, businessType=1, businessId=10001, wait=12ms, run=340ms
```

## Build and tests

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

Install managame-common and managame-network first. Tests cover ordering and refusal in the runtime and its
executors, route keys, the Dispatcher with replies and failures, interceptors around handlers (a feature switched
off, once for a message), task interceptors around every entry, a player
gateway over real TCP, events, timers, and HTTP routes over real connections.
