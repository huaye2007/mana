[English](README.md) | 中文

# managame-runtime

一个游戏服进程内，所有 domain 共用一个 `GameRuntime`。玩家请求、事件、定时器、其他服务器的请求、HTTP 调用和回调都以
`GameTask` 的形式经 `GameRuntime.execute` 执行，上下文说明任务在哪条路由上执行、为谁执行。domain 和路由键都相同的任务按提交顺序逐个执行，不同路由的任务可以并行执行。

```
消息 ────────── Dispatcher ──┐
事件 ────────── EventBus ────┤
定时器 ──────── GameTimer ───┼──> GameRuntime.execute(context, task) ──> 该 domain 的 RouteExecutor
HTTP ────────── HttpRoutes ──┤                                           同一 (domain, routeKey) 逐个执行
回调 ────────────────────────┘
```

依赖 managame-common 和 managame-network（HTTP 用到）。

## 快速开始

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

## 上下文

所有业务逻辑都带着一个 `Context` 执行：

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `domain` | int | 执行域，例如玩家、公会、世界；决定使用哪个执行器和顺序规则 |
| `routeKey` | long | 同一 domain 内路由键相同的任务逐个执行 |
| `businessType` | byte | `businessId` 的类别，例如角色、公会；没有时为 0 |
| `businessId` | long | 任务为谁执行，例如当前操作的玩家 |
| `metadata` | `Metadata` | 随之传递的业务字段，例如 trace id |

- `GameContext` 是普通的上下文：`GameContext.of(domain, key)`、`GameContext.of(domain, key, type, id)` 或
  `new GameContext(domain, key, type, id, metadata)`。
- 传给 Dispatcher 的来源上下文在路由前可以使用 0。实际任务的 `routeKey` 必须非零，负数有效。`execute`、`handOn`、两种 `call` 和所有定时器都遵守这一规则。启动异步工作前，可用 `runtime.checkRoute(domain, key)` 提前校验目标路由。
- 任务内部用 `Context.current()` 取得当前任务的上下文。用 `Context.hasCurrent()` 判断当前线程是否在执行任务。
- `GameContext.copyOf(context)` 得到一份普通副本，用于针对同一对象的新工作，带着路由和上下文此刻的 metadata。请求的副本不能应答该请求。
- `context.put(key, value)` 往上下文的 metadata 里设置一个值，让包在所有任务外面的那一层加上任务要读的东西，见[拦截器](#拦截器)。`Metadata` 本身从不改变：上下文换成一份新的，所以只有这个上下文能看到这个值；之前已经拿走它 metadata 的地方，比如一份副本、分发消息时的来源，仍是拿走时的样子。上下文的其它字段都不会变。
- `RequestContext` 在此基础上增加 `reply(result)` 和 `fail(errorCode)`，用于有人在等待结果的工作。只有第一次应答有效，可以在任意线程、在任务返回之后应答。请求一定会得到应答：任务抛异常时 runtime 以 `RUNTIME_EXECUTION_ERROR` 应答，`execute` 拒绝任务时以拒绝的错误码应答。`fail(errorCode, args...)` 还可以带上字符串参数，例如错误提示里要显示的数值，由来源按自己的格式放置；HTTP 请求要显示的是文案，由编解码器根据它们生成。

### 回到原路由继续执行

玩家 1001 想查询玩家 1002 的等级。`playerService.getLevel` 是游戏提供的查询方法，`request` 是玩家 1001 的请求上下文。

```java
runtime.call(PLAYER, 1002L, playerService::getLevel)
       .then(request::reply);
```

runtime 把这次调用分成两个 `GameTask`。

1. `call` 在玩家 1002 的路由上调用 `playerService.getLevel(1002L)`。目标玩家 ID 既是路由键，也是方法参数。
2. `then` 回到玩家 1001 的路由，调用 `request.reply(level)` 把查到的等级发给玩家 1001。

在发起调用的游戏任务里调用一次 `.then(...)` 才会提交。只写 `call(...)` 不执行，重复提交或换一个上下文提交会抛出 `IllegalStateException`。

目标任务使用 `GameContext.of(domain, key)`。要指定业务身份或传递 metadata，仍可用 `runtime.call(target, task, onResult)`，传入完整的 `Context` 和无参的 `Callable`。两种写法都会将结果排回原路由，并恢复原上下文。

如果目标 domain 未注册或路由键为 0，两种写法都会在提交前抛出 `IllegalArgumentException`。调用方可以捕获异常，用自己的错误码应答原请求。

两步之间原路由可能先执行其他任务，处理结果时要重新读取当前状态。两个任务互不等待，虚拟线程和普通线程都适用。

目标方法抛异常时，默认跳过成功回调，原请求以 `RUNTIME_EXECUTION_ERROR` 失败。业务也可以在 `.then(onResult, onFailure)` 中自行处理异常。例如，查询失败时给玩家返回业务错误码。

```java
runtime.call(PLAYER, 1002L, playerService::getLevel)
       .then(request::reply, cause -> request.fail(PLAYER_QUERY_FAILED));
```

- 正常返回（包括 `null`）只调用 `onResult`。目标方法抛异常时只调用 `onFailure`，参数是原始异常。两个回调都在调用方的原路由、原上下文中执行。
- 提供 `onFailure` 后，由业务负责应答原请求。目标任务的拦截器和 runtime 的 `errorHandler` 仍能看到原始异常。回调自身抛异常时按普通任务异常处理。
- 拦截器拒绝目标任务时，两个回调都不执行，原请求以 `RUNTIME_EXECUTION_ERROR` 失败。路由参数错误仍由调用方同步捕获。
- 如果发送默认失败应答或将 `onFailure` 提交到原路由时抛出异常，错误处理器收到的仍是目标方法的原始异常。调用它的 `getSuppressed()` 可以查看应答或提交异常。

如果无需回到原路由处理结果，直接使用 `runtime.execute(context, task)` 即可。在虚拟线程路由上，查数据库这类阻塞调用只会卡住自己的键，可以直接调用。

### 处理连接断开等外部通知

`runtime.handOn(context, task)` 用于 runtime 之外已经发生、没有第二次机会的事，比如玩家的连接断开、别的服务器断开，它们的清理必须执行：

```java
@Override public void onInActive(Connection connection) {           // 在 EventLoop 上，不是游戏任务
    long roleId = connection.get(SESSION).roleId();
    runtime.handOn(GameContext.of(PLAYER, roleId, ROLE, roleId), context -> players.leave(roleId));
}
```

不管这条路由有多满，任务都会排进去：拒绝它并不能让已经发生的事不发生，只会让路由上保存的状态和事实对不上；只触发一次的定时器不受过载限制，也是这个道理。只有已关闭的 runtime 才会拒绝它。它不是给请求用的：客户端可以重发的东西走 `execute`，正是 `execute` 的拒绝让路由不会无限堆积；而经 `handOn` 进来的量受它的来源限制，一条连接只会断开一次。

## Domain、执行器与路由键

每个 domain 用 `domain(id, executor)` 注册一个执行器，路由键由业务决定。

**执行器**

启动时用 `RouteExecutors` 为每个 domain 创建自己的执行器。两种内置执行器使用同一套业务代码，每个任务开始时都不会继承上个任务的中断标记。业务状态按路由键和上下文访问，不要依赖同一路由的任务始终运行在同一个 Java 线程上。

runtime、内置执行器和 `GameTimer` 创建的线程不继承创建者的 `InheritableThreadLocal` 值，初始线程上下文类加载器为系统类加载器。工作线程可能复用，业务代码自行设置的线程局部变量要在任务结束前清理。

- `virtualThreads()` 为每个忙碌的键启动一个虚拟线程。任务阻塞只影响自己的键。第一个任务直接执行，只有在该键忙时又来了任务，才会为它分配一个等待队列，同一个键共用这一个队列。
  `virtualThreads(maxPendingPerKey, idleTimeout)` 可以设置每个键的等待上限和空闲时间，默认值分别为 4096 个等待任务和 60 秒。空闲时间从该键最后一个任务结束时算起。清理线程定期回收空闲时间已满的键和队列。以上两种用法都不限制键数，内存占用随近期访问过的不同键数量增长。
  如果需要限制缓存的键数，例如键由客户端提供，可以用 `virtualThreads(maxPendingPerKey, idleTimeout, maxKeys)`。空闲键也占名额。达到上限后拒绝新键，已有键仍可接收任务，直到各自的等待队列已满。两种超限都返回 `ROUTE_EXECUTOR_OVERLOADED`。通过 `handOn` 交接的任务可越过这两个上限。
- `striped(threads)` 用乘法散列将每个键固定到一个平台线程，低位相同的一批 ID（例如同服在同一毫秒内生成的 ID）也能分散到多个线程。线程编号属于内部实现，版本升级后可能变化。一个阻塞任务会卡住同一线程上的所有键。`striped(threads, maxPendingPerThread)` 默认每线程最多等待 65 536 个任务。
  每个线程只有一个先进先出队列，`handOn` 可以越过等待上限，仍然按提交顺序排队。提交方在每段 1 024 个槽位的数组中预留位置。工作线程每次最多连续执行 64 个就绪任务，有任务就执行，无需等满一批。队列为空时先短暂自旋，随后挂起。连续快速唤醒时逐步提高自旋上限，等待较久后恢复初始上限。
- 自定义 `RouteExecutor` 需要实现 `execute`、`shutdown` 和 `awaitTermination`。如果会因过载拒绝任务，还要实现 `handOn` 来越过上限。
  要保证停服时仍能跨域提交后续任务，`pending()` 必须实时返回执行中和排队中的任务总数。它默认返回 0，此时 runtime 可能在这个执行器仍有工作时关闭其他域。
  实现 `maxPending()` 可提供[最大积压指标](#指标)。执行器已有完成数时，可以通过 `completedTasks()` 返回对应的 `LongSupplier`。

可能阻塞在数据库调用上的任务适合虚拟线程。短小的纯计算任务可以用真实的键分布测一下 striped。工作线程自旋时会和 EventLoop 争用 CPU，选择线程数时也要带上网络流量比较。两种执行器都会串行处理同一个键。等待上限要考虑域能容忍的延迟，例如前方有 100 个任务，每个执行 1 ms，排队就要 100 ms。用突发流量检查 `tasks.pending`、`routes.max_pending` 和 `tasks.refused`，还要考虑可以越过上限的接续任务。

**路由键**

业务用 `businessIdDomains(List.of(PLAYER))` 指定哪些域可以按来源的 `businessId` 路由。列出的域必须在构建完成前注册执行器。
Dispatcher、EventBus 和 HttpRoutes 在注册处理器时，按以下顺序选定一条规则。

1. `@HandleMethod`、`@EventMethod` 或 `@HttpMethod` 的 `routeKey` 指定消息成员，取该成员的值。
2. `@Domain` 的 `routeKey` 指定非零 `long` 常量。方法上的 `@Domain` 会整体替换类上的 `@Domain`。
3. Dispatcher 和 EventBus 仅在列入 `businessIdDomains` 的域中使用来源的 `businessId`。

没有可用规则时注册失败。`@Domain` 的 `routeKey` 为 0 表示未指定。选定规则后读到 0 或 null 会直接拒绝路由，不再尝试下一条规则。
此时或取值方法抛出 `IllegalArgumentException` 时，Dispatcher 应答 `INVALID_ROUTE_KEY`，HttpRoutes 返回 400。取值方法抛出其他运行时异常时，记录错误日志，分别应答 `RUNTIME_EXECUTION_ERROR` 和 HTTP 500。此时任务尚未开始。

```java
@Domain(value = WORLD, routeKey = 1)
class Rankings {
    @HandleMethod HandleResult overall(Overall request) { ... }
    @HandleMethod(routeKey = "rankType") HandleResult ranking(Ranking request) { ... }
}
```

总榜固定走键 1，分类榜按请求的 `rankType` 路由。访问同一份状态的任务要选同一条路由，不同路由的任务可能并发执行。

以 `routeKey = "guildId"` 为例，先在消息类中依次查找 `guildId()`、`getGuildId()` 和字段 `guildId`，再逐级向父类查找。
成员类型必须是 `byte`、`short`、`int`、`long`、`char` 或对应的包装类型。注册时编译为方法句柄，成员缺失或类型不符会立即报错。

路由不改变业务身份。公会处理器替玩家执行时，`businessType` 和 `businessId` 仍属于该玩家。HTTP 请求和任务外发布的事件没有玩家身份，处理器需要指定消息成员或固定键。

迁移旧代码时，注册执行器改用 `domain(id, executor)`，固定键移到处理器的 `@Domain`，使用业务 ID 的域单独声明。需要计算键时可以在消息上提供无参方法。自定义入口可以直接构造上下文交给 `runtime.execute`，注解入口使用 `AnnotatedMethod.route(source, message)`。

## 处理器：注解声明，批量注册

处理器就是带注解的方法，启动时把声明这些方法的对象传给 `register` 批量注册。
`Dispatcher`、`EventBus` 和 `HttpRoutes` 的 builder 会在整批校验通过后才加入这批处理器。
如果注册失败，之前成功的批次保持不变，修正后只需在原 builder 上重试失败的这一批。
已经构建的实例不受后续注册影响。

| 注解 | 处理什么 | 入口 |
| --- | --- | --- |
| `@Domain(id)` | 在类或单个方法上指定 domain 和可选的固定 `routeKey` | |
| `@HandleMethod` | 消息 | `Dispatcher` |
| `@EventMethod` | 事件 | `EventBus` |
| `@HttpMethod(path)` | HTTP 请求，默认 POST，可用 `method` 指定 | `HttpRoutes` |
| `@Cron(domain, routeKey, value)` | 按日历时间执行，必须指定非零固定键。见[定时任务](#定时任务) | `GameTimer` |

大多数处理器只需要消息。`@HandleMethod` 和 `@EventMethod` 按运行时类型精确匹配，注册时只接受具体类或数组，拒绝基本类型、接口和抽象类。整数消息请使用 `Integer`。HTTP 按请求方法和路径匹配，编解码器可以为基本类型参数提供包装值。需要读取上下文字段或稍后应答的处理器可以在消息前加一个上下文参数。

重写泛型父类的处理方法时，在子类的具体方法上标注处理器注解。框架只注册该方法对应的消息类型，编译器生成的桥接方法和被重写的父类方法不会重复注册。

`@HandleMethod` 返回 `HandleResult`，`@HttpMethod` 返回 `HttpResult`、编解码器能写出的自定义类型或 `FullHttpResponse`。两者只有声明为 void 时才能稍后通过上下文应答。有返回类型的方法返回 null 是 bug，以 `RUNTIME_EXECUTION_ERROR` 应答，并交给错误处理器。注册时方法被编译成 method handle，调用时不走反射。缺少 `@Domain`、参数不对、`@HandleMethod` 返回其他类型、消息里没有 `routeKey` 指定的成员、同一个消息有两个处理器或上下文类型不兼容时，注册会抛 `IllegalArgumentException`。

## Dispatcher：玩家请求与其它消息

Dispatcher 不知道任何包格式。业务自己解码数据包，把消息连同它的来源上下文、以及一个按自己格式应答的回调一起交给 Dispatcher。

```java
@Domain(PLAYER)
class Shop {
    @HandleMethod HandleResult prices(AskPrices ask) {                  // 常规写法：传入消息，返回应答
        return HandleResult.ok(catalog.prices(ask.category()));
    }
    @HandleMethod HandleResult sell(HandleContext context, Sell sell) { // 业务逻辑要知道当前操作的玩家时才取上下文
        return market.sell(context.businessId(), sell.item());
    }
    @HandleMethod void rank(HandleContext context, AskRank ask) {       // 或者要稍后在任意线程应答时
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

业务自己写的网关：每个连接一个会话，自己的包格式，只用 Dispatcher 执行消息。

```java
record Session(Connection connection, long roleId) {}                 // 业务自己的会话，不是 Context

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

    /** 消息以谁的身份执行：会话的角色、在它自己的路由上，带上包里随消息传来的数据。 */
    private static GameContext context(Session session, Packet packet) {
        long role = session.roleId();
        Metadata metadata = packet == null ? Metadata.empty() : packet.metadata();
        return role == 0 ? new GameContext(LOGIN, 0, (byte) 0, 0, metadata) : new GameContext(PLAYER, role, ROLE, role, metadata);
    }
}
```

- 来源是消息带进来的上下文，由入口为每条消息建立：谁在执行（比如连接登录的角色），以及消息的 metadata（比如 trace id）。处理器的注解决定 domain 和路由规则。会话是业务自己的东西，不进入 runtime；入口给它绑定角色，比如在登录的应答里。
- 应答经回调回去，回调里捕获了回去的路（连接、包的序号），所以上下文不需要连接，稍后在别的线程上应答也一样。在请求之外推送给玩家（来自定时器或别的玩家的路由），走业务自己维护的角色到会话的登记，由网关维护。
- 回调最多调用一次，在应答发生的线程上执行，不能阻塞。单向消息不传回调。
- 所有结果都以 `HandleResult` 交给回调，字段是 `code`、`data` 和 `args`：成功时是 `SUCCESS` 和返回结果；失败时是错误码和原样的参数，没有参数时是空数组，框架自己的失败也一样。它们放在包里的什么位置由业务决定，例如放在失败包的 body 里。
- 处理器返回 `HandleResult.fail(code, args...)` 表示失败，处理器之下的业务逻辑像返回结果一样把它逐层返回。异常表示 bug，不是业务失败：以 `RUNTIME_EXECUTION_ERROR` 应答，并交给错误处理器。
- 失败码包括 `HANDLER_NOT_FOUND`、`INVALID_ROUTE_KEY`、runtime 拒绝时的 `RUNTIME_CLOSED` 和 `ROUTE_EXECUTOR_OVERLOADED`，以及路由发生意外错误或处理器抛异常时的 `RUNTIME_EXECUTION_ERROR`。
- 完整可运行的示例：`src/test/java/cn/managame/runtime/dispatch/PlayerGatewayExampleTest.java`。
- 把消息交给同一个 Dispatcher 的所有入口共用它的处理器。

## 拦截器

拦截器有两种，各管一件事：

| 拦截器 | 包住什么 | 拿到什么 | 用来做什么 |
| --- | --- | --- | --- |
| Dispatcher 的 `HandleInterceptor` | 每个 `@HandleMethod`，一条消息一次 | 上下文、处理器的 `Method`、消息 | 和请求有关的事：登录检查、出问题的功能临时关掉、按消息类型限流 |
| runtime 的 `TaskInterceptor` | 每个任务：处理器、事件、HTTP 接口、定时器，以及之后续接请求的任务 | 上下文 | 和每个任务都有关的事：把 trace id 放进日志上下文、`context.put`、保存任务改过的东西 |

请求的检查放在 `HandleInterceptor` 里：它知道是哪个处理器、哪条消息；续接请求的任务也不会再经过它，否则中途改了主意的检查会把做了一半的请求拒掉。

### 包住处理器

```java
class FeatureSwitch implements HandleInterceptor {        // 出问题的功能，不停服就能关掉
    private final Set<Class<?>> closed = ConcurrentHashMap.newKeySet();

    public boolean before(HandleContext context, Method handler, Object message) {
        if (!closed.contains(handler.getDeclaringClass())) return true;
        context.fail(FEATURE_CLOSED);
        return false;                                     // 处理器不再执行
    }
}

class LoginCheck implements HandleInterceptor {           // 登录前只能执行登录 domain 的处理器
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

- 每条消息只执行一次，紧贴着处理器，在处理器的路由和线程上，在 runtime 的 `TaskInterceptor` 里面。所以可以读这条路由上的数据，比如玩家的等级。
- `handler` 是处理器的 `java.lang.reflect.Method`：能读到它的类、方法名，以及应用加在类或方法上的注解，比如应用自己的 `@Feature("shop")`，按名字开关功能。`message` 是处理器将要拿到的消息。
- 所有把消息交给这个 Dispatcher 的入口都经过它，客户端网关和别的服务器进来的入口一样，检查只写一处。
- 续接请求的任务、事件、定时器都不经过它；没有到达处理器的消息也不经过它：没有处理器的、路由不了的、被 runtime 拒绝的。
- 路由先于 `LoginCheck`。按 `businessId` 路由的请求在未登录时会因键为 0 收到 `INVALID_ROUTE_KEY`。如果要返回业务自己的未登录错误，在网关分发前检查登录状态。
- `before` 按拦截器添加的顺序执行，然后是处理器，再按相反顺序执行 `before` 返回了 true 的那些拦截器的 `after`。`before` 返回 false 时，处理器和之后的 `before` 都不再执行，也不会交给错误处理器，因为拒绝不是错误。被拒绝的请求由拦截器自己应答，没有应答时以 `RUNTIME_EXECUTION_ERROR` 应答，因为请求一定会得到应答。
- `after` 拿到处理器或后面某个 `before` 抛出的异常，没有则为 null。处理器返回的应答此时已经发出；void 的处理器可能之后才应答。
- `before` 或 `after` 抛异常时，和处理器抛异常一样处理：请求以 `RUNTIME_EXECUTION_ERROR` 应答，已经应答过的除外，异常交给错误处理器。
- 没有添加拦截器时 Dispatcher 原样调用处理器（`DispatchThroughputBenchmark.dispatchIntercepted` 测量了一个什么都不做的拦截器）。

### 包住每个任务

`TaskInterceptor` 在 runtime 的每个任务执行前后运行，不管任务来自哪个入口：Dispatcher 的处理器、事件、HTTP 接口、定时器和定时任务，以及用 `runtime.execute` 回到某条路由上继续的工作（它本身也是一个任务）。拦截器在任务的路由和线程上运行，`Context.current()` 就是任务的上下文。每个拦截器都会看到所有任务，由它自己按 domain 或上下文的类型决定怎么做：

```java
class Trace implements TaskInterceptor {                  // 不管从哪个入口进来，每个任务都有 trace id
    public boolean before(Context context) {
        if (!context.metadata().contains(TRACE)) context.put(TRACE, newTraceId());
        return true;
    }
}

class SavePlayer implements TaskInterceptor {             // 不管是请求、定时器还是事件改了玩家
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

- `before` 按拦截器添加的顺序执行，然后是任务，再按相反顺序执行 `after`。只有 `before` 返回 true 的拦截器才会执行 `after`，所以 `before` 里设置的东西（比如日志上下文里的 trace id）一定会被 `after` 清掉。某个 `after` 抛异常时，其余的 `after` 仍会执行。
- `before` 返回 false 表示拒绝任务：任务和之后的 `before` 都不再执行，也不会交给错误处理器，因为拒绝不是错误。被拒绝的请求由拦截器自己应答，没有应答时以 `RUNTIME_EXECUTION_ERROR` 应答，因为请求一定会得到应答。它看不到处理器和消息，而且续接请求的任务、事件、定时器也会经过它，后两者没有人可以应答：要按请求的内容来拒绝，放到 `HandleInterceptor` 里。
- `after` 拿到任务或后面某个 `before` 抛出的异常，没有则为 null，后面的 `before` 拒绝任务时也是 null。任务执行中给出的应答此时已经发出。
- `before` 用 `context.put(key, value)` 放进上下文的东西（如上面的 `Trace`），后面的拦截器、任务本身都从 `context.metadata()` 读到；任务之后发起的东西在发起时拿上下文的 metadata，所以事件、定时器、对别的进程的调用也带着它。只有这里能覆盖所有入口：消息的来源、HTTP 请求、Cron 带来的 metadata 是什么就是什么，往往是空的。
- 每条消息、每个事件、每个 HTTP 请求都有自己的上下文；用 `GameContext` 设置的周期定时器和 cron 定时器，每次触发用它的一份拷贝，所以也各有自己的。续接请求的任务用的是请求原来的上下文，能读到之前放进去的值。应用自己留着、一个接一个任务反复使用的上下文对象，会留着放进去的值。`put` 只在任务自己的线程上调用。
- `before` 或 `after` 抛异常时，和任务抛异常一样处理：请求以 `RUNTIME_EXECUTION_ERROR` 应答，已经应答过的除外，异常交给错误处理器。`before` 抛异常时，任务和之后的 `before` 同样不再执行。
- 没有添加拦截器时 runtime 原样执行任务；每添加一个，每个任务多两次调用（`ExecuteThroughputBenchmark.executeIntercepted` 测量了一个什么都不做的拦截器）。
## 事件

```java
record LevelUp(long playerId, long guildId, int level) {}   // 只是数据，不知道任何 domain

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

任务内外都可以直接发布。EventBus 根据两个订阅者的注解，分别向 `(PLAYER, 1001)` 和 `(GUILD, 7)` 提交任务。
升级的玩家由 `event.playerId()` 指定。两个订阅者通过 `Context.current().businessId()` 读到的都是发布者的身份，任务外发布时为 0。

- 每个订阅者都是独立任务。与发布者同路由的订阅者在发布任务结束后执行，其他路由的订阅者可以与发布任务并行执行。同一条路由按发布顺序收到事件。所有订阅者共享同一个事件对象，建议使用不可变事件。
- 订阅者继承发布任务的 metadata，在任务之外发布时 metadata 为空。
- 事件按精确类型匹配订阅者，按注册顺序提交任务。路由或提交失败时继续投递给其他订阅者，最后抛出第一个异常。后续异常会附加到第一个异常上，遇到与第一个相同的异常实例时跳过附加。
- 上下文参数的类型为 `GameContext`（或 `Context`）。

## 定时器

```java
GameTimer timer = new GameTimer(runtime);    // 默认 10 ms 一格；new GameTimer(runtime, tick) 可修改

// 在任务中：在当前路由上执行，使用当前上下文的普通副本
Scheduled expiry = timer.after(Duration.ofSeconds(30), context -> buffs.expire(context.businessId()));
timer.at(building.finishMillis(), context -> building.complete());
// 任意位置：使用自己给出的上下文
timer.every(GameContext.of(WORLD, 1), Duration.ofMinutes(1), context -> world.tick());

expiry.cancel();
timer.close();
```

- `after`、`at`、`every` 和 `cron` 在创建定时器时检查目标路由，domain 未注册或键为 0 就立即抛出 `IllegalArgumentException`。
- Netty 的 `HashedWheelTimer` 每走一格检查一次到期定时器。大量定时器同时到期或路由繁忙时，任务实际开始执行可能晚于一格。
- 时间轮的线程只负责把到期任务交给 runtime，业务逻辑和其它任务一样在路由上执行。
- 所有定时器都按[游戏时间](#游戏时间)判断是否到期。`after` 从当前游戏时间起算一段时长。`at` 直接接受毫秒时间戳，适合用数据库里的到期时间恢复任务。已经到期的任务会排到下一次时间轮检查，两者都不会在调用线程直接执行业务。
- `every` 按固定频率执行，第一次在一个周期之后。时间轮延迟时只尝试触发一次，然后按原计划调度下一个未来时刻。例如周期为 100 ms，原定 100 ms 的触发延迟到 350 ms，时间轮会跳过 200 和 300 ms 两次，下一次仍在 400 ms。上一次还没结束或路由已满时会跳过本次触发。做 tick 的业务要读实际经过的时间。每个时间轮每 5 秒最多告警一次，DEBUG 记录跳过的详情。runtime 关闭后定时器停止。
- 用 `GameContext` 设置的 `every` 和 `cron`，每次触发用它的一份拷贝：每次触发都是一个独立的任务，所以一次触发放进上下文的东西（比如拦截器给它的 trace id）不会带到下一次。
- `after` 和 `at` 只触发一次，路由已满也能提交。到期时 runtime 已经关闭则无法提交。
- 任务拦截器拒绝某次触发时，在原路由调用 `GameTask.refused`。如果 runtime 拒绝提交，回调在定时器线程执行，只能做非阻塞清理。周期任务后续仍可触发。主动取消、上次尚未完成或时间轮延迟而跳过的触发都不会执行 `run` 或 `refused`。
- `GameTimer.close()` 会取消待触发的任务并释放时间轮。已经交给 runtime 的任务仍可能执行。关闭后仍可设置定时器，返回的定时器已取消，不会触发。在该定时器的时间轮线程上调用 `close()` 会抛出 `IllegalStateException`，定时器保持原状态，其他线程仍可关闭它。
- 定时器取消或执行完毕后，`Scheduled` 会断开对 Netty 超时对象的引用，避免通过已停止的时间轮间接保留其他任务。
- 在定时器自己的路由上取消后，它不会再执行。在队列中等待时被取消的任务也会跳过任务拦截器，避免已取消的超时任务通过拦截器应答原请求。在别的线程上取消时，`cancel` 返回的同时可能正好有一次开始执行。

### 按键管理的定时器

业务代码按"这个定时器是干什么的"来取消，玩家下线时一次全部取消，不用为每个定时器保存一个 `Scheduled`：

```java
record BuffExpiry(int buffId) {}                                              // 键：record 或字符串都可以

// 放在应用保存玩家内存状态的地方，玩家上线时创建
TimerGroup timers = timer.group();

// 在玩家的任务里：带着当前任务上下文的普通副本
timers.after(new BuffExpiry(buffId), buff.duration(), context -> buffs.expire(buffId));   // 再设一次就重新计时
timers.every("regen", Duration.ofSeconds(5), context -> player.regenerate());
timers.at("vip", player.vipUntilMillis(), context -> player.expireVip());
// 或者带上自己构造的上下文，路由要和当前任务相同
timers.after(GameContext.of(PLAYER, playerId, PLAYER_ID, playerId), "offline", Duration.ofMinutes(5), context -> player.unload());
timers.cancel(new BuffExpiry(buffId));                                        // buff 被驱散
timers.cancelAll();                                                           // 玩家下线
```

- 组内的 `after`、`at`、`every` 和 `cron` 多接受一个键。每个定时器在设定时使用当前任务的上下文，或显式传入的同路由上下文。组本身不保存上下文。
- 一个键对应一个定时器。同一个键再设一次，原来的那个会被取消，所以给 buff 续期就是重新设它的定时器。一次性定时器在路由上执行任务或处理拦截器拒绝之前离开组，两个回调都可以再设同一个键。
- 组由应用持有，和连接一样：放在这条路由的内存状态里，比如在线玩家或开着的副本的对象。`GameTimer` 不保存任何组，定时器都取消后丢掉组没有任何代价。
- 组只能在同一条路由的任务里使用，定时器也在这条路由上执行。在任务之外调用组的方法会抛 `IllegalStateException`，传入别的路由的上下文会抛 `IllegalArgumentException`。在所属路由上取消或替换的定时器之后不会再执行。
- 在所属路由上优先使用 `timers.cancel(key)`。也可以在其他线程上调用返回的 `Scheduled.cancel()`。取消成功时只移除对应的定时器，不会误删同一个键下的新定时器。跨线程取消时，某次触发可能已经开始执行。

### 定时任务

```java
class DailyJobs {
    @Cron(domain = WORLD, routeKey = 1, value = "0 0 5 * * *")                    // 每天 05:00:00
    void resetDaily() { world.resetDaily(); }

    @Cron(domain = GUILD, routeKey = 7, value = "0 0 20 * * SAT")
    void openWar(GameContext context) { war.open(); }
}

List<Scheduled> jobs = timer.register(List.of(new DailyJobs()));                 // 排上每个 @Cron 方法
timer.cron(GameContext.of(WORLD, 1), activity.cron(), context -> activity.open()); // 代码里的同等写法，比如表达式来自配置
```

- 表达式 6 段：秒、分、时、日、月、周。每段是 `*`、一个值、范围 `a-b`、列表 `a,b` 或步长（`*/15`、`5/20`、`9-17/2`）；月可写 `JAN`–`DEC`，周可写 `SUN`–`SAT` 或 `0`–`7`（0 和 7 都是周日）；`?` 等同于 `*`。日和周都写了具体值时，满足其一就触发，与 Unix cron 相同。不支持 `L`、`W`、`#`。
- 方法不带参数，或带一个 `GameContext`（即 `GameContext.of(domain, routeKey)`），返回值忽略。旧代码中省略了 `routeKey` 的 `@Cron` 需要补上该业务所属路由的非零键。键为 0、方法签名或表达式不对、domain 未注册时，`register` 抛 `IllegalArgumentException`，整批任务都不会排期。
- `cron` 和 `@Cron` 使用[游戏时间](#游戏时间)和游戏时区。在同一时区从 04:00 拨到 06:00，原定 05:00 的任务会尝试触发一次，跨过多天也只尝试一次。切换时区则从新时区的当前时间开始找下一次。夏令时跳过的本地时刻不触发，重复的只触发一次。停机期间错过的不补。上一次还没结束或被 runtime 拒绝时，按 `every` 的规则跳过。

## HTTP

```java
record SendMail(long roleId, String title, String text) {}
record GuildNotice(long guildId, String text) {}

@Domain(PLAYER)
class PlayerAdmin {
    @HttpMethod(value = "/mail", routeKey = "roleId") String mail(SendMail mail) {          // POST；参数就是请求体
        mails.send(mail.roleId(), mail);
        return "ok";
    }
}

@Domain(GUILD)
class GuildAdmin {
    @HttpMethod(value = "/notice", routeKey = "guildId")     // 从请求体读出，在 GUILD:guildId 上执行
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

- 接口只有一个参数，由编解码器从请求中读出，通常就是请求体。路径在监听的 contextPath 之下精确匹配；方法默认为 POST，需要其它方法时用 `method` 指定，例如 `@HttpMethod(value = "/status", method = "GET")`。
- `routeKey` 读的就是这个参数，所以 `@HttpMethod(value = "/notice", routeKey = "guildId")` 按请求体上的那个成员路由。使用固定键时可以写 `@Domain(value = WORLD, routeKey = 1)`。
- 接口一般用不到上下文。需要时在接口内调用 `HttpRequestContext.current()`，或者把它声明为第一个参数：`(HttpRequestContext context, SendMail mail)`。通过它可以取 `request()`（读请求头和查询参数，接口返回前可读）、`remoteAddress()`，以及用 `reply` / `fail` 稍后应答。
- 每个 HTTP 请求都有独立的空来源上下文，`businessType` 和 `businessId` 都是 0。即使域已列入 `businessIdDomains`，也必须在 `@HttpMethod` 指定消息成员或在 `@Domain` 指定固定键，否则注册失败。编解码器可以从请求体和查询参数填充参数对象。
- 状态码：未知路径 404；方法不对 405 并带 `Allow`；编解码器读不出参数 400，路由抛 `IllegalArgumentException` 也是 400；任务被拒绝（已关闭、过载）503；接口抛异常 500。
- 辅助方法：`HttpRequests.query`、`longQuery`、`text`。

**返回值**：接口的返回值就是它的应答，类型按需要选：

```java
@HttpMethod(value = "/mail", routeKey = "roleId") HttpResult mail(SendMail mail) { return HttpResult.ok(mails.send(mail)); }    // 接口统一的格式
@HttpMethod(value = "/pay/notify", routeKey = "roleId") PayAck payNotify(PayNotice notice) { return new PayAck("SUCCESS"); }    // 对方指定的格式
@Domain(value = WORLD, routeKey = 1)
@HttpMethod(value = "/export", method = "GET") FullHttpResponse export(FullHttpRequest request) { ... }   // 自己定状态码和响应头
```

- `HttpResult` 的字段是 `code`、`data` 和 `msg`（给调用方看的文案），用 `HttpResult.ok(data)` 和 `HttpResult.fail(code, msg)` 创建。它和其它返回值一样经过编解码器，所以 JSON 库不用额外处理就能写成 `{code, data, msg}`。
- 失败一律交给编解码器的 `encodeFailure`，与接口的返回类型无关：任务被拒绝、抛异常、在上下文上 `fail` 都是如此。接口要用自己的类型应答失败时，直接返回该类型。任务被拒绝时接口根本没有运行，所以仍是编解码器的格式。

**编解码器**负责读取参数、写出结果和失败响应。参数是 `FullHttpRequest` 的接口直接拿到请求本身，返回 `FullHttpResponse` 的原样发送，这两种都不经过编解码器。

默认的 `HttpCodec.basic()` 把 `String` 参数读成 UTF-8 请求体，`byte[]` 读成请求体字节。写出时文本按 UTF-8 `text/plain`，`byte[]` 和 `ByteBuf` 按 `application/octet-stream`。`HttpResult` 成功时写出 `data`，失败时把 `msg` 作为文本写出，并释放丢弃的 `data` 中由它持有的那份引用，例如 `ByteBuf`。遇到不支持的引用计数结果，默认编解码器也会先释放它持有的引用，再报告编码失败。`FullHttpResponse` 应直接返回，无需包装进 `HttpResult`。使用默认编解码器时，接口参数类型不受支持会在 `build()` 时报错。需要 JSON 时，可以用自己的库实现 `HttpCodec`。

```java
class JsonCodec implements HttpCodec {
    private final ObjectMapper mapper = new ObjectMapper();

    public Object decode(FullHttpRequest request, Type type) throws IOException {
        return mapper.readValue(new ByteBufInputStream(request.content()), mapper.constructType(type));
    }

    public FullHttpResponse encode(Object result) throws IOException {
        // 字符串、数字也按 JSON 写（"ok" 写成带引号的 "ok"），客户端始终按 JSON 解析；想让文本按纯文本返回，加上：
        // if (result instanceof CharSequence || result instanceof byte[]) return HttpCodec.basic().encode(result);
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK,
                Unpooled.wrappedBuffer(mapper.writeValueAsBytes(result)));
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        return response;
    }
}
```

解码在连接的 EventLoop 上、调用接口之前进行。编解码器必须返回最终响应。如果 `encode` 抛出异常、返回 null 或 1xx 响应，runtime 会用 `RUNTIME_EXECUTION_ERROR` 调用 `encodeFailure`。如果 `encodeFailure` 出现上述情况，runtime 会返回空的 500 响应。被丢弃的 1xx 响应由 runtime 释放。

多个线程同时调用 `reply` 或 `fail` 时，只有第一个取得应答权的调用会编码。拦截器已应答并返回 false 后，runtime 跳过默认失败响应的编码。重复应答返回 false，并释放交给它的引用计数响应或载荷。

`encodeFailure(errorCode, args)` 默认在任务被拒绝时返回 503，其它情况返回 500，正文为错误码。重写此方法可以用游戏自己的文案表生成失败响应。

```java
public FullHttpResponse encodeFailure(int errorCode, String[] args) throws IOException {
    return encode(HttpResult.fail(errorCode, messages.format(errorCode, args)));
}
```

## 错误与关闭

- `execute` 在关闭后抛带 `RUNTIME_CLOSED` 的 `GameRuntimeException`，执行器已满时抛带 `ROUTE_EXECUTOR_OVERLOADED` 的，任务都不会执行。如果是请求，会先以该错误码应答。domain 未注册或目标键为 0 时抛 `IllegalArgumentException`。
- 任务被拦截器拦下、拦截器在任务前抛异常或 runtime 拒绝提交时，会调用任务的 `refused(context)` 代替 `run`。任务持有的资源（例如 HTTP 请求缓冲区）在 `run` 结束时和 `refused` 里都要归还。提交被拒绝时，即使清理抛出异常，调用者收到的仍是原始拒绝异常，可以用 `getSuppressed()` 查看清理异常。
- `Dispatcher`、`HttpRoutes` 和 `GameTimer` 处理拒绝时，只有应答或清理又抛出异常才记录 ERROR 日志。正常拒绝不会触发 ERROR 日志。
- 任务抛出的异常交给错误处理器，默认记录日志（`builder.errorHandler((context, cause) -> ...)`）。
  任务抛出异常时，runtime 解除上下文绑定后仍在工作线程上发送失败应答、调用错误处理器。在这里调用 `close()` 会抛出 `IllegalStateException`。需要停服时可以调用 `shutdown()`，再由其他线程等待结束。
  错误处理器抛异常或计数器更新失败时，runtime 记录错误并继续处理这条路由的任务。计数器更新失败不影响请求应答。
- 限流和关闭只针对从外部进来的工作。在游戏任务里调用 `execute` 不会因为过载或关闭被拒绝，已接受的工作能把开始的事做完。任务在 runtime 之外发起的工作经它的 `continuation()` 回来，同样不会因为过载被拒绝：一条路由超出上限的量，最多是正在回来路上的结果数；只有已关闭的 runtime 会以 `RUNTIME_CLOSED` 拒绝它。其它调用方都算入口，它们的任务可能被拒绝；例外是用 `handOn` 交进来的、已经发生且没有第二次机会的事，它同样只会被已关闭的 runtime 拒绝。任务不断给自己交工作时同样会越过所有限制，可以从 `routes.max_pending` 发现。
- `shutdown()` 拒绝来自外部的任务，无需等待任务结束就返回。多个线程同时调用也只启动一次关闭流程。已接受的任务继续执行，也可以继续交出工作。所有 domain 都没有工作后执行器才关闭。`awaitTermination(timeout)` 等到这一步，`close()` 两者都做。先关闭各入口（服务器、RPC、定时器等），再关闭 runtime，这样 RPC 回调带回来的工作进来时 runtime 还能接受。
- 游戏任务及其失败回调可以调用 `shutdown()`，也可以用 `isTerminated()` 或 `awaitTermination(Duration.ZERO)` 查询状态。在这些回调或任务中调用 `close()`，或在停服开始后用正超时等待，都会抛出 `IllegalStateException`。
- runtime 关闭时实时检查各 domain 是否还有任务。内置执行器找到第一个未完成任务就停止本次扫描，自定义执行器通过 `pending()` 提供当前积压。游戏任务内部交出的工作、continuation 和显式的 `handOn` 直接交给 `RouteExecutor.handOn`。执行器自身关闭后，即使键已经有队列，`execute` 和 `handOn` 也都会拒绝新任务，已接受的任务继续执行完。

### 接入外部异步客户端

由客户端接入层负责把回调排回原路由，业务处理器直接使用返回的结果。如果客户端已提供这个保证，就无需再次排队。

接入层在发起调用的游戏任务里用 `runtime.continuation()` 保存原上下文。在游戏任务之外获取会抛出 `IllegalStateException`。
外部线程收到结果后，用 `Continuation.execute(task)` 将任务排回原路由。成功、失败和多次返回的结果都可以这样处理。
如果底层缓冲区在回调返回时释放，要先解析出独立的结果再交给任务。直接从外部线程调用 `runtime.execute` 会被当作新请求，路由满时可能被拒绝。

## 游戏时间

`GameTime` 是整个进程统一的业务时钟和时区，业务代码都从这里取时间：`currentTimeMillis()`、`now()`（游戏时区下的日期时间）、`zone()`、`clock()`。时区只在这里设一次，默认系统时区：

```java
GameTime.setZone(ZoneId.of("Asia/Shanghai"));   // 启动时设一次，日期和 cron 都按它读
GameTime.advance(Duration.ofDays(1));           // 拨快一天
GameTime.advance(Duration.ofHours(-2));         // 在此基础上回拨两小时
GameTime.resetClock();                           // 回到系统时钟，保留时区
```

`setClock` 同时替换时钟和时区，清除之前累积的偏移。测试时可用 `GameTime.setClock(Clock.fixed(instant, GameTime.zone()))` 固定时间，再用 `advance` 逐步推进。此时尚未到期的任务只等待调时通知，不会轮询。对正常走时的时钟，调时后它会继续走时。`resetClock` 清除偏移，在当前游戏时区恢复系统时间。

- `advance(Duration.ZERO)` 和重复设置当前时区都不会触发定时任务重排。
- 通过 `GameTime` 调时后，业务立即读到新时间。每个时间轮异步按最新时间重排待触发的任务，短时间内多次调时可能合并。测试时请等目标任务执行后再恢复时钟。已经交给 runtime 的任务不会因回拨而撤回。
- 拨快跨过到期时间时，一次性任务触发一次，周期任务和日历任务最多尝试一次，然后按原计划找到下一个未来时刻。回拨时保留下次触发时间，同一次注册不会重复触发已经处理过的时刻。取消后重新注册会重新计算。
- 如果直接修改了自定义时钟的内部时间，请再次调用 `GameTime.setClock` 通知时间轮。使用完应关闭 `GameTimer` 以注销通知。网络超时、任务耗时统计和告警限频仍按真实经过的时间计算。

## 日志

经 `System.Logger` 输出，可以接任意日志实现，见工作区 README。

| Logger | 内容 |
| --- | --- |
| `cn.managame.runtime` | INFO 记录启动、开始关闭和关闭完成。DEBUG 记录被拒绝的任务、回收的空闲路由队列。WARNING 按 `slowQueue` 和 `slowTask` 的设置分别报告排队和执行耗时。默认错误处理器用 ERROR 记录失败任务。 |
| `cn.managame.runtime.dispatch` | INFO 记录处理器和拦截器数量。DEBUG 记录消息映射、拒绝和拦截。ERROR 记录路由或提交任务时的意外错误。 |
| `cn.managame.runtime.event` | INFO：事件总线的订阅者数量。DEBUG：每种事件的订阅者。 |
| `cn.managame.runtime.http` | INFO：HTTP 接口数量。DEBUG：每个接口、每个错误请求。ERROR：无法执行或无法应答的请求。 |
| `cn.managame.runtime.timer` | INFO 记录排上的 `@Cron` 方法。DEBUG 记录每次调度 cron 以及每次跳过或拒绝的路由键。跳过和拒绝在同一时间轮上每 5 秒最多打印一条 WARNING。触发失败记 ERROR。 |

## 指标

`GameRuntime.builder().metrics(metrics)` 通过 common 的 `Metrics` 上报，默认使用 `Metrics.noop()`。
每个执行域在启动时注册以下六项指标，统一只带 `domain` 标签。业务任务执行期间，指标统计不读时钟。

固定线程执行器（striped）在任务完成后推进队列的读取位置。采集时汇总各工作线程的读取位置，正常任务执行期间无需额外更新指标。
虚拟线程每完成一个任务只累加一次。自定义执行器已有完成数时，可以通过 `completedTasks()` 返回
`LongSupplier` 供采集时读取。默认返回 `null`，由 runtime 逐次计数。

| 指标 | 类型 | 含义 |
| --- | --- | --- |
| `managame.runtime.tasks.executed` | counter | 在域内执行结束的任务数，包括抛异常或被拦截器中止的任务 |
| `managame.runtime.tasks.failed` | counter | 任务或拦截器抛出异常的次数。业务返回失败码不计入 |
| `managame.runtime.tasks.refused` | counter | 提交时因过载或关闭而被拒绝的任务数。这些任务不计入执行次数 |
| `managame.runtime.timer.skipped` | counter | 上次尚未完成而跳过的次数，加上时间轮错过的完整周期数。提交被拒绝计入 `tasks.refused` |
| `managame.runtime.tasks.pending` | gauge | 整个域内执行中和排队中的任务总数 |
| `managame.runtime.routes.max_pending` | gauge | 单个路由键的最大积压。使用 striped 时取各线程积压的最大值 |

一次请求可以产生多个任务。例如玩家请求访问公会域，再回到玩家域处理结果，玩家域计两次执行，公会域计一次。
采集时才读取执行器的积压。内置执行器一次扫描同时计算总积压和最大积压。先读任意一项，扫描结束后 10 毫秒内，另一项可以复用一次结果。重复读取同一项会重新扫描。直接查询执行器和停服检查始终读取实时状态。
`close()` 会尝试移除每个 domain 的两个 gauge 和绑定到执行器的完成数计数器。构建期间注册出错时，runtime 会清理已经注册的这两类指标，包括当前 domain 中已注册的部分。调用方收到最初的异常，可以用 `getSuppressed()` 查看后续清理异常。要区分过载和关闭，可以看拒绝时返回的错误码。

### 排队和执行耗时告警

两项配置独立生效，阈值必须为正，无需配置指标后端。默认都关闭，runtime 不为任务计时。

```java
GameRuntime runtime = GameRuntime.builder().domain(PLAYER, RouteExecutors.virtualThreads())
        .slowQueue(Duration.ofMillis(200)).slowTask(Duration.ofMillis(100)).build();
```

`slowQueue` 记录从提交到开始执行的等待时间。上例中，等待达到 200 ms 的任务会在开始执行前告警，每个域每 5 秒最多一次。`slowTask` 还会在任务结束时读时钟，每个执行达到 100 ms 的任务都会告警。两种告警都包含路由和业务标识。

```
WARNING Slow queue; domain=3, routeKey=88, businessType=1, businessId=10001, wait=240ms
WARNING Slow task; domain=3, routeKey=88, businessType=1, businessId=10001, wait=12ms, run=340ms
```

## 构建与测试

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

先安装 managame-common 和 managame-network。测试覆盖 runtime 及其执行器的顺序与拒绝、路由键、Dispatcher 的应答与失败、包住处理器的拦截器（按功能开关、只执行一次）、包住所有入口的任务拦截器、基于真实 TCP 的玩家网关、事件、定时器，以及基于真实连接的 HTTP 路由。
