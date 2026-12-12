[English](README.md) | 中文

# managame-data

游戏服务器的数据放在内存里，写入在后台进行。业务代码只在内存里读写实体；每秒一轮，把变化的数据批量写到应用选定的地方。
游戏数据只有两种形状，各有一个 Repository，另有一个用于日志：

| Repository | 内存里 | 按什么加载 | 例如 |
| --- | --- | --- | --- |
| `SingleRepository<K, E>` | `Map<K, E>`，按 `@Id` | id | 玩家、公会 |
| `GroupRepository<K, E>` | `Map<GroupKeys, Map<K, E>>`：按 `@GroupKey` 的值分组，每组按 `@MapKey` 成一个 Map | 所有 `@GroupKey` 字段相等 | 玩家的物品、任务、邮件 |
| `LogRepository<E>` | 不缓存 | 从不读回 | 物品流水、登录日志 |

依赖 managame-common 和 [Caffeine](https://github.com/ben-manes/caffeine)，后者在内存里保存各 Repository 的实体。这个项目
不认识任何数据库：`EntityMapper` 负责加载和写入实体，`LogWriter` 负责写日志，由应用为每个 Repository 选定：

| 项目 | 提供 |
| --- | --- |
| [managame-data-mysql](../managame-data-mysql/README.zh-CN.md) | `MysqlEntityMapper` 和 `MysqlLogWriter` |
| [managame-data-mongo](../managame-data-mongo/README.zh-CN.md) | `MongoEntityMapper` |
| 应用自己 | 任意 `LogWriter`，例如通过 HTTP 上报日志；或自己的 `EntityMapper` |

| 包 | 内容 |
| --- | --- |
| `cn.managame.data` | 业务代码使用的：`GameData`、各 Repository、`GroupKeys`、`MapKeys`、`DataException`、`DataFailure`、`DataErrorHandler`、`DataOperation` |
| `cn.managame.data.annotation` | `@Id`、`@GroupKey`、`@MapKey` |
| `cn.managame.data.spi` | 数据库或日志去处要实现的：`EntityMapper`、`LogWriter`，以及它们读取的 `EntityType`、`EntityField`、`Change`，还有默认的重试规则 `RetryableFailures`，和用来包住另一个 Mapper 的 `DelegatingEntityMapper` |
| `cn.managame.data.internal` | 内部实现；只是为了让其他包能调用才是 public，不是 API，任何版本都可能变 |

## 快速上手

实体是普通的类：既不是 static 也不是 transient 的字段都会保存。

```java
public class Player {                // 存 MySQL 时加 @Table(name = "player")，存 MongoDB 时加 @Collection(name = "player")
    @Id private long id;
    private String name;
    private int level;
    private Map<Integer, Long> items = new ConcurrentHashMap<>();
    private transient long lastSeen;                                // 不保存
    Player() {}
}

public class Item {
    @Id private long uid;            // 实体的主键
    @GroupKey private long playerId; // 按它加载一组
    @MapKey private int slot;        // 在组内唯一，组的 Map 以它为 key
    private int configId, count;
    Item() {}
}

public record ItemLog(long playerId, int configId, int delta) {}    // 日志可以是任意类
```

Repository 是只带类型参数、不用写方法的子类：

```java
public class Players extends SingleRepository<Long, Player> {}
public class Items extends GroupRepository<Integer, Item> {}    // K 是 @MapKey 字段的类型
public class ItemLogs extends LogRepository<ItemLog> {}
```

启动时构建一次，并指定每个 Repository 的数据写到哪里；类可以用集合传入（方便容器集成扫描后传入），也可以逐个列出：

```java
LogWriter logService = (logType, logs) -> http.post("/logs/" + logType.getSimpleName(), json.encode(logs));

GameData data = GameData.builder()
        .repositories(new MysqlEntityMapper(dataSource, json), List.of(Players.class, Items.class))
        .logRepositories(logService, List.of(ItemLogs.class))
        .errorHandler(failures::save)                     // 必填：保存未能写入的数据
        .build();
Players players = data.repository(Players.class);

Player player = players.getOrCreate(id, Player::new);    // 数据库里没有时创建并插入
players.update(id, p -> p.levelUp());                    // 修改和登记一步完成
Map<Long, Player> friends = players.getAll(friendIds);   // 不在内存的一次加载
Map<Integer, Item> bag = data.repository(Items.class).getGroup(GroupKeys.of(id));
data.repository(ItemLogs.class).insert(new ItemLog(id, 5001, -1));
...
data.close();                                            // 写完剩下的修改
```

## 实体

- **字段。** 既不是 static 也不是 transient 的实例字段都会保存，父类字段在前；不能是 final。字段的命名和存储方式由 Mapper
  决定，给它准备位置也是：MySQL 和 MongoDB 的 Mapper 默认在构建 GameData 时把表或集合缺的东西建出来，也可以设置成交给
  应用自己管。
- **无参构造器**，可以是私有的。加载时用它创建实体，因此在构造时初始化的集合字段加载后仍是同一种类：
  `items = new ConcurrentHashMap<>()` 加载回来还是 ConcurrentHashMap（`EntityField.valueType()` 把这个类型告诉 Mapper）。
- **Key。** `@Id`、`@GroupKey`、`@MapKey` 字段是整数类型或 String，由应用分配（没有自增 id，因为插入是之后才写的），且永不
  修改。多个 GroupKey 或 MapKey 字段各需一个不同的 `order`：组 key 按这个顺序写成 `GroupKeys.of(a, b)`，map key 写成
  `MapKeys.of(a, b)`，即各值用 `':'` 连接。

## 读取和修改

- **读取只碰内存。** 不在内存里的实体或组在请求的线程上加载，无论同时有多少线程在要都只加载一次：它们都等这一次加载，拿到
  同一批实例。请求的线程在等待数据库返回时会阻塞：在虚拟线程上没有问题（managame-runtime 的 Route 默认就是虚拟线程），绝不能
  在 Netty EventLoop 上调用。一组数据总是整组加载，读和写都一样。读取返回的数据是实时的，只用于读；修改实体和组要通过
  Repository。
- **一次读多个。** `getAll(ids)` 返回这些 id 中存在的实体，按传入顺序以 id 为 key。不在内存的那些通过 Mapper 的一次
  `loadAll` 读出（MySQL 里每一百个 id 一条 `WHERE id IN (...)`）。这期间对其中某个 id 的 `get` 也可能去读它；谁先存进内存，
  两边返回的就是谁的实例。
- **修改实体后要登记**：`update(entity)`，或通过 `update(id, change)` / `update(groupKey, mapKey, change)` 修改，这样不会
  忘记登记。写入的是写入那一刻实体的状态，由写入线程在那时读取。
- **实体的集合字段要线程安全**（ConcurrentHashMap、CopyOnWriteArrayList），因为写入线程可能在业务代码修改它们时读取。集合
  字段用普通 java.util 类初始化或没有初始化时，`build` 会记一条 WARNING。
- **同一实体一次只改一处。** 每个方法都可以在任何线程调用，但同一个实体的修改由应用保证串行，例如放在实体所属的 Route 上
  执行。
- **每个任务都用 id 去 `get` 实体**，不要跨任务持有，例如存在会话对象里：超过 `cacheExpire` 没用到的实体会离开内存，之后的
  `get` 会加载出另一个实例，这时再改手里那个旧实例，就会把它替换掉，丢失在另一个实例上做的修改。
- **内存知道哪些行存在。** 对内存中已有的 id 调用 `insert` 会抛 `IllegalStateException`；对已知不存在的 id 调用 `update`
  会抛异常，调用 `delete` 则什么都不做。`get` 一个数据库里没有的 id 时会记住这一点，再次询问不会再查数据库。修改不在内存里的
  id 从不读取数据库。
- **离开内存。** 超过 `cacheExpire`（30 分钟）没有用到的实体或组会离开内存，被 `evict` 的也一样。之后再读会重新加载，并把
  还没写入的修改叠加在数据库返回的结果上：用的是同一批实例，所以重新加载永远不会比内存里的数据旧。
- **整表常驻。** 能放进内存又一直要读的表（例如公会）用 `preloadedRepositories(mapper, types)` 注册：build 时通过 Mapper 的
  `loadTable` 整表读入，之后什么都不离开内存。内存里没有的 id 或组就是不存在，所以读取从不查库；`all()` 列出全部实体（或组）。
  修改照常写入；`evict` 会抛异常，因为丢掉一个实体会让它看起来像被删除了。

## 新数据免查库

开服时，几分钟内会创建成千上万个角色，每个角色都要向几十个 Repository 要自己的数据，而这些表里还没有它的任何一行。
不管是 SingleRepository 还是 GroupRepository，读数据库都只经过 `EntityMapper` 的三个方法，而且每个都带着 `EntityType`：
`load`、`loadAll` 和 `loadGroup`。所以想省掉这些查询的应用，在真正的 Mapper 外面包一层自己的 Mapper，由它替新角色直接
回答，不去问数据库。`DelegatingEntityMapper`（在 `cn.managame.data.spi` 包里）把每个调用原样转给交给它的 Mapper，应用只需
覆写加载的几个方法；不需要这个功能的应用直接用真正的 Mapper 即可。Repository 按数据库里没有数据继续：`get` 返回 null 并
记住，组从空开始，之后插入的数据照常写入。

```java
/** 按应用自己的约定：角色 id 的字段一律命名为 roleId。 */
final class NewRoleMapper extends DelegatingEntityMapper {
    private final Set<Long> newRoles;   // 创角时加入；十分钟后移除，或者在淘汰它的数据时移除
    /** 按角色存的类型，build 时判定一次：@Id 名为 roleId 的记 -1，否则记 roleId 在 @GroupKey 字段里的位置。 */
    private final Map<EntityType, Integer> roleKey = new ConcurrentHashMap<>();

    NewRoleMapper(EntityMapper mapper, Set<Long> newRoles) {
        super(mapper);
        this.newRoles = newRoles;
    }

    @Override public void prepare(EntityType type) {
        super.prepare(type);
        if (type.groupKeys().isEmpty()) {
            if (type.id().name().equals("roleId")) roleKey.put(type, -1);
            return;
        }
        for (int i = 0; i < type.groupKeys().size(); i++)
            if (type.groupKeys().get(i).name().equals("roleId")) roleKey.put(type, i);
    }

    @Override public Object load(EntityType type, Object id) throws Exception {
        return roleKey.containsKey(type) && newRoles.contains(id) ? null : super.load(type, id);
    }

    @Override public List<Object> loadAll(EntityType type, Collection<?> ids) throws Exception {
        if (!roleKey.containsKey(type)) return super.loadAll(type, ids);
        List<Object> stored = new ArrayList<>(ids);
        stored.removeIf(newRoles::contains);
        return stored.isEmpty() ? List.of() : super.loadAll(type, stored);
    }

    @Override public List<Object> loadGroup(EntityType type, GroupKeys key) throws Exception {
        Integer place = roleKey.get(type);
        return place != null && newRoles.contains(key.valueAt(place)) ? List.of() : super.loadGroup(type, key);
    }
}

GameData data = GameData.builder()
        .repositories(new NewRoleMapper(new MysqlEntityMapper(dataSource, json), newRoles), List.of(Players.class, Items.class))
        .errorHandler(failures::save)
        .build();
```

- **一个类型是什么，在 `prepare` 里判定一次。** GameData 在 build 时对每个实体类型调用它一次，所以每次加载只多一次查找，
  不用遍历字段。示例按 key 字段的名字判定，不需要注解；想用注解的应用可以从 `EntityField.field()` 读自己的注解。按别的
  key 存的类型原样透传。
- **只有确定数据库里没有这个 key 的数据时才回答"没有"。** 这个 key 的数据一旦离开内存（超过 `cacheExpire` 没用到，或被
  `evict`），再回答"没有"就会让它以空的状态回来，之后的写入会和数据库里已有的行冲突。所以把一个角色算作新角色的时间要
  短于 `cacheExpire`（从创角算起），并且应用一淘汰它的数据就把它移出。这期间该角色的行也只能由本进程写：别的进程直接
  写进数据库的行会被漏掉。
- 还有未写入修改的 key 会带着这些修改回来：Repository 把它们叠加在 Mapper 返回的结果上。
- 加载在请求的线程上执行，这期间要同一个 key 的其他线程都在等，所以覆写的方法要么用内存里的信息回答，要么把调用转下去。

## 写入

每隔 `flushInterval`（1 秒）一轮，写入自上一轮以来变化的数据：

- **每一行每轮只写一次**，写它的最新状态，不管改了多少次。插入后又更新，写为一次插入；插入后又删除，什么都不写；删除后又
  插入，写为 `DELETE_INSERT`，即替换。与等待中的修改不能衔接的修改（例如更新一行已删除的数据）会在调用线程上抛异常。
  一行在某一轮正在写它的时候又被修改，下一轮会再写一次。
- **不同类型并行写入**，每种实体同一时刻只由 `writeThreads`（4）个线程中的一个写入，因此同一行的修改按顺序写入。每种
  类型先写删除，所以一行可以使用同一轮里被删掉那行的唯一值。修改按 `batchSize`（500）分批交给 Mapper，每批只有一种操作。
  同一个组里各行的替换总是放在同一批，这一批可以超过 `batchSize`：互换 map key 的行（例如互相挪到对方槽位的物品）只有
  一起写才写得进去，先删后插。
- **跨组转移**时，先从原组删除，再创建新对象、复制数据并插入目标组。新对象可沿用原 id，也可以分配新 id。
  各分段按同一轮次边界收集分组实体的插入和删除，目标组的插入不会抢在原组的删除之前。两个业务调用仍各自生效。
- **可重试的失败**由 Mapper 或 Writer 的 `isRetryable` 判断。整批留到下一轮，同一去处连续两次出现可重试失败，
  本轮暂停向它写入。删除或替换遇到可重试错误时，该类型剩余的批次也等待。判断本身抛异常时，同样保留整批。
  遇到可重试错误的插入可能已经提交，下一轮按 `DELETE_INSERT` 重写。明确拒绝的插入仍按插入处理，避免重复主键覆盖原记录。
- **其他失败**会拆成单行重写，同组替换仍一起写。一行都没写成功时，保留整批并告警，单行独自失败时同样保留。
  有成功的行时，仍被拒绝的行交给 `DataErrorHandler`，临时失败的行继续等待。删除或替换被拒绝且仍待保存时，
  后面的独立记录可以继续写入，原 id 的删除未完成时，同 id 的插入先等待。后续批次写入失败可能与尚未释放的唯一键有关，
  这些失败也留到下轮。仍有失败的记录等待时，`flush()` 会抛异常。
- **`flush()`** 立刻写入调用之前的所有实体修改，写完才返回；有失败时抛 `DataException`（`DATA_SAVE_FAILED`）。它不等待日志。
- **`close()`** 拒绝之后的修改，然后写入等待中的修改；写入失败时每个 flush 间隔重试一次，最多持续 `shutdownTimeout`
  （30 秒）。仍未写入的逐条交给 `DataErrorHandler`，应用可以把它们存到别处。关闭期间只要有数据被放弃，包括拆批时放弃的坏行，close 就会抛出 `DATA_SAVE_FAILED`。关闭进程时要调用它，在那之前
  它的线程会让 JVM 一直运行。它是关闭的最后一步：先让修改数据、写日志的业务线程全部停下，再关它。关闭期间的修改会被写入或拒绝，
  但这期间插入的日志可能写不出去；框架不跟踪进行中的插入，正确性靠这个关闭顺序保证。
- **崩溃**会丢失尚在内存中等待写入的修改。数据库变慢或发生故障时，积压可能超过一个 flush 间隔。

`DataErrorHandler` 收到一个 `DataFailure`：错误码（`DATA_SAVE_FAILED`，日志是 `DATA_LOG_SAVE_FAILED`）、实体类型、操作、
实体（删除一个从未进过内存的实体时是它的 id）或日志，以及原因。它一次只处理一个失败。它是必填的，没有设置时 `build` 抛
`IllegalStateException`：只记日志等于丢掉数据，所以要存到之后还能重写的地方，例如本地文件。

## 日志

`LogRepository` 的队列最多容纳 `logQueueCapacity` 条日志（默认 100,000 条），包括正在写入的批次。每轮按插入顺序分批交给 `LogWriter`。重试的日志留在队首，同类型的后续批次等到下一轮。队列满时
（例如目的地不可用期间），`insert` 返回 false 并把日志交给 `DataErrorHandler`。日志从不读回，所以可以是任意类，包括 record，
读取哪些内容由 Writer 决定。日志插入后不要再修改。

日志和实体分开写入：日志有自己的轮次（同样每个 `flushInterval` 一轮），在自己的线程 `game-data-log` 上一种接一种地写。日志
目的地变慢或连不上（例如日志服务超时）时，既不会拖慢实体的写入轮次，它的失败也不会让 `flush()` 失败；`flushLogs()` 立刻
写入日志，有失败时抛 `DataException`（`DATA_LOG_SAVE_FAILED`）。`close()` 在各自的线程上同时写实体和日志，谁也不占用对方的
`shutdownTimeout`。

通过 HTTP 上报的 Writer 写成一个 lambda 即可。日志失败时的处理和实体修改一样：Writer 判为可重试的失败，整批留到下一轮；
其他失败拆成单条再写一遍，只有这批里有日志写成功了，失败的那些才会被丢弃。若希望 503 这类应答直接整批留下、不再逐条重试，
就为它们抛出自己的异常，并在 `isRetryable` 里识别：

```java
class LogService implements LogWriter {
    public void write(Class<?> logType, List<Object> logs) throws Unavailable { ... }
    public boolean isRetryable(Throwable failure) { return failure instanceof Unavailable || LogWriter.super.isRetryable(failure); }
}
```

## 直接操作数据库

应用保留交给 Mapper 的 `DataSource` 或 `MongoDatabase`，想怎么用就怎么用，例如管理后台的查询和报表；框架不包装其中任何东西。
Repository 持有的数据以内存为准，数据库落后它一轮：

- **要读到最新状态**，先调用 `flush()`。
- **Repository 持有的行只通过 Repository 修改**，并且在持有它们的那台服上修改，不要用 SQL 或驱动直接改：下一轮写入会用内存
  里的版本覆盖数据库里的。没有注册给任何 Repository 的表，应用可以随意修改。

## 统计

`data.stats()` 可以在任何线程调用，读出每个 Repository 当前保存了什么、build 以来各轮写入做了什么，开销小到可以每隔几秒读一次，
交给应用自己的监控：

```java
for (EntityStats stats : data.stats().entities())
    if (stats.waiting() > 100_000) alert(stats.entityType().getSimpleName() + ": " + stats.waiting() + " changes waiting");
```

| `EntityStats` | |
| --- | --- |
| `cached` | 内存里的实体数（GroupRepository 为组数），Caffeine 的估计值 |
| `waiting` | 等待写入的修改，含正在写的这一轮：一直上涨说明数据库跟不上 |
| `written`、`failures`、`dropped` | build 以来：写入的修改、失败的写入（不论是否重试）、交给 DataErrorHandler 的修改 |
| `cache` | Caffeine 的 `CacheStats`：命中、未命中、加载、加载失败、加载耗时和淘汰数；`minus` 算出两次读数之间的变化 |

`LogStats` 有 `queued`（含正在写入的批次）、`written`、`refused`（队列满被拒）、`failures` 和 `dropped`。每个数各自读取，彼此不保证同一时刻。

## 指标

`managame.data.write.rounds` 和 `managame.data.write.round_nanos` 两个计数器分别累计非空写入轮次和耗时（纳秒），
按 `writer` 区分实体（`entity`）和日志（`log`）。对照两个计数器的增量和积压量，可以判断写入是否跟得上。

`metrics(Metrics)` 把同样的数字通过 common 的 `Metrics` 报给应用的监控，应用把它接到自己的后端，和桥接 `System.Logger` 一样；默认是 `Metrics.noop()`。这些数字缓存、变更集和日志队列本来就在数，后端采集时才去读，所以读、改、写的开销和不接指标时一样。`close()` 会移除这些指标。

按实体 Repository 上报，标签 `entity` 是实体类的类名：

| 指标 | 类型 | 回答的问题 |
| --- | --- | --- |
| `managame.data.changes.waiting` | gauge | 等待写入的修改，含正在写的这一轮：一直上涨说明数据库跟不上 |
| `managame.data.changes.written` | counter | 写入的修改 |
| `managame.data.changes.write_failures` | counter | 失败的写入，一批或拆开后的一条各算一次，不论是否重试：它在涨而没有修改被放弃，说明数据库连不上，或者某一行一直失败 |
| `managame.data.changes.dropped` | counter | 被放弃并交给 `DataErrorHandler` 的修改：处理器不保存就丢了 |
| `managame.data.cache.entries` | gauge | 内存里的实体数（GroupRepository 为组数），含记住"不存在"的 id |
| `managame.data.cache.hits`、`managame.data.cache.misses` | counter | 从内存读到的次数，和没读到的次数 |
| `managame.data.cache.loads`、`managame.data.cache.load_failures` | counter | 从数据库加载成功和抛异常的次数；`getAll` 的读取不计在内 |
| `managame.data.cache.load_nanos` | counter | 加载花的时间：除以 `loads` 就是业务线程等数据库的平均时长 |
| `managame.data.cache.evictions` | counter | 因为没人用而离开内存的实体或组 |

按日志 Repository 上报，标签 `log` 是日志类的类名：

| 指标 | 类型 | 回答的问题 |
| --- | --- | --- |
| `managame.data.logs.queued` | gauge | 队列里等待的日志：接近 `logQueueCapacity` 说明日志的去处跟不上 |
| `managame.data.logs.written` | counter | 写入的日志 |
| `managame.data.logs.refused` | counter | 队列满被拒的日志，已交给 `DataErrorHandler` |
| `managame.data.logs.write_failures` | counter | 失败的写入，不论是否重试 |
| `managame.data.logs.dropped` | counter | 一轮写入放弃并交给 `DataErrorHandler` 的日志 |

## 自己的 EntityMapper

一个 `EntityMapper`（在 `cn.managame.data.spi` 包里）服务注册给它的所有实体类型：build 时每种类型调用一次
`prepare(EntityType)`，之后是 `load`、`loadAll`（默认逐个 `load`；能一条查询读完的覆盖它）、`loadTable`（只用于整表常驻的
Repository；默认抛异常，让 build 失败）、`loadGroup` 和
`write(type, operation, batch)`，批里的每个 `Change` 给出实体的 id 和
要读取的实体。`EntityType` 列出要保存的字段（`EntityField`：名字、类型、`valueType`、读、写，以及用于读注解的 Java 字段）、
key 字段，并能创建新实例。失败后重写同一批必须无害：一批在一个事务里写，或者每个实体都幂等地写。更新一个数据库里已没有的
实体时，可以把这一行重新写入（MySQL 的 Mapper 是这样），也可以失败（MongoDB 的是这样）。`isRetryable` 的默认规则是
`RetryableFailures.isRetryable`，检查通用 JDBC 异常、网络异常与超时，包括异常链和被抑制的异常。
各数据库适配器补充自己的错误码和驱动异常。以前依赖默认规则识别 MySQL 错误码或 MongoDB 异常类名的自定义 Mapper，
现在需要自行判断，或把判断交给相应的数据库 Mapper。提交结果未知时应判为可重试。
无事务时应按 id 幂等写入最终值，累加操作在重放时可能重复生效。

想改变现有 Mapper 对某些调用的处理时，继承 `DelegatingEntityMapper` 把它包起来，而不是重写一个 Mapper：它把每个调用都
转下去，包括 `isRetryable` 和 `loadTable`，应用只覆写自己要回答的那几个，见[新数据免查库](#新数据免查库)。

## 配置

| 设置 | 默认值 | |
| --- | --- | --- |
| `repositories(EntityMapper, Collection)` | | 实体 Repository 及保存它们的 Mapper |
| `preloadedRepositories(EntityMapper, Collection)` | | 整表常驻内存、build 时读入的实体 Repository |
| `logRepositories(LogWriter, Collection)` | | 日志 Repository 及写它们的 Writer |
| `flushInterval` | 1 秒 | 多久写一次；崩溃时大约丢失这么多 |
| `batchSize` | 500 | 每批的修改或日志数 |
| `writeThreads` | 4 | 同时写入的实体类型数；日志有自己的线程 |
| `cacheExpire` | 30 分钟 | 未使用的实体或组在内存里保留多久 |
| `shutdownTimeout` | 30 秒 | close 最多尝试多久 |
| `logQueueCapacity` | 100,000 | 每个 LogRepository 最多等待的日志数 |
| `errorHandler` | 必填 | 接收被放弃的数据，由应用保存 |
| `metrics` | `Metrics.noop()` | Repository 上报指标的去处，见[指标](#指标) |

`build` 在启动任何东西之前读取所有实体类，并让每个 Mapper 和 Writer 做准备：类不合适抛 `IllegalArgumentException`，缺少
设置抛 `IllegalStateException`，Mapper 或 Writer 准备时抛出的异常原样抛出。加载失败抛 `DataException`（`DATA_LOAD_FAILED`）。

## 线程

业务线程读取、加载不在内存的数据并登记修改；一个名为 `game-data` 的线程发起实体的每一轮并清除过期的条目，`game-data-write-N`
线程写入一轮里的各种实体，`game-data-log` 线程按自己的轮次写日志。
登记修改时只锁住一种类型六十四分之一的行，所以业务线程之间很少互相等待；业务线程做的任何事都不会等待写入。

## 日志

经 `System.Logger` 输出，可以接任意日志实现，见工作区 README。

| Logger | 内容 |
| --- | --- |
| `cn.managame.data` | INFO：GameData 启动（Repository 数量、写入间隔与写线程数）、每张整表常驻的表读入的行数与耗时、关闭完成。DEBUG：每个 Repository、每轮有内容的写入（写入数、留待下一轮数、丢弃数、耗时）。WARNING：不是线程安全的实体集合；一行都没写成功、留到下一轮的一批，带它的第一个失败原因。ERROR：写入轮次或 DataErrorHandler 出错。 |

## 构建与测试

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

先安装 managame-common。测试运行在一个内存版的 `EntityMapper` 上，它表现得像数据库一样（保存行的副本，一批要么全写要么
不写，拒绝重复 id 和更新不存在的行），并能模拟连不上、确认丢失和拒绝坏数据。覆盖：
- 写入插入、更新和删除；只加载一次并保留实体；记住不存在的 id；
- 一行改多次只写一次，插入后删除不写，删除后插入被替换；
- 分组：加载、修改、多字段的 key，被淘汰的组带着未写入的修改回来，带着原 id 挪到另一个槽位或另一个组的物品回到它现在
  所在的位置，互换槽位的物品不管批次在哪里结束都能写入、批次拆开重写时仍然一起写；
- 多个线程同时要同一个 id 或组时只加载一次；不用的条目离开内存，被淘汰的实体以同一个实例带着未写入的修改回来；
- `getAll`：既不在内存也没有修改的 id 一次加载，`get` 和 `getAll` 同时加载同一个 id 时最后只有一个实例，失败的 `getAll`
  不在内存留下任何东西；
- 统计：等待、写入、失败和放弃的修改，缓存的命中、未命中和加载，日志的排队、拒绝和写入；
- 整表常驻：build 时读入整表、之后读取从不查库，`all()`，修改照常写入，拒绝 `evict`，没有 `loadTable` 的 Mapper 让 build 失败；
- 通过应用自己的 Writer 写日志：按顺序写入，Writer 判为可重试的失败会保留，被拒的日志丢弃而其他照常写入，一批里一条都
  写不进去时全部保留，队列满时拒绝，
  日志目的地卡住再失败也不会拖住实体的写入；
- 失败：坏行丢弃而其他照常写入，连不上数据库期间保留修改，一批里一行都写不进去时全部保留，单独失败的行留到同批有别的行
  写成功为止，确认丢失的插入重写而不产生重复，更新已不存在的行被报告，一行正在写入时对它做的修改或删除由下一轮完成，close
  交出未能写入的数据；
- 包在 Mapper 外面的 Mapper（`DelegatingEntityMapper`）：新角色的 `get`、`getOrCreate`、`getAll` 和组都不读数据库，其他
  角色、不按角色存的类型照常读库，角色不再算新之后重新读库，过早淘汰时未写入的修改不丢，没有覆写的调用原样转下去；
- 构建时拒绝不合适的类和注册，原样抛出 Mapper 的异常，以集合传入 Repository；
- 业务线程修改玩家和物品的同时，每隔几毫秒写入一轮。
