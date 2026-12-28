[English](README.md) | 中文

# managame-data

游戏服务器的数据放在内存里，写入在后台进行。业务代码只在内存里读写实体；每秒一轮，把变化的数据批量写到应用选定的地方。
游戏数据只有两种形状，各有一个 Repository，另有一个用于日志：

| Repository | 内存里 | 按什么加载 | 例如 |
| --- | --- | --- | --- |
| `SingleRepository<ID, E>` | `Map<ID, E>`，按 `@Id` | id | 玩家、公会 |
| `GroupRepository<MK, E>` | `Map<GroupKeys, Map<MK, E>>`：按 `@GroupKey` 的值分组，每组按 `@MapKey` 成一个 Map | 所有 `@GroupKey` 字段相等 | 玩家的物品、任务、邮件 |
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
| `cn.managame.data.annotation` | `@Repository`、`@Preload`、`@Id`、`@GroupKey`、`@MapKey` |
| `cn.managame.data.spi` | 数据库或日志去处要实现的：`EntityMapper`、`LogWriter`，以及它们读取的 `EntityType`、`EntityField`、`Change`，还有 `RetryableFailures`、`InsertFailureException`、`UnknownWriteResultException` 和用来包住另一个 Mapper 的 `DelegatingEntityMapper` |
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
    Player(long id) { this.id = id; }
    public void levelUp() { level++; }
}

public class Item {
    @Id private long uid;            // 实体的主键
    @GroupKey private long playerId; // 按它加载一组
    @MapKey private int slot;        // 组内查找用的内存 Map 键
    private int configId, count;
    Item() {}
    public void addOne() { count++; }
}

public record ItemLog(long playerId, int slot, int delta) {}    // 日志可以是任意类
```

Repository 是只带类型参数、不用写方法的子类。应用可以通过运行时注解
`cn.managame.data.annotation.Repository` 扫描单条、分组和日志仓库。显式注册时可省略该注解。

```java
@Repository
public class Players extends SingleRepository<Long, Player> {}  // @Id 是 long，ID 用 Long
@Repository
public class Items extends GroupRepository<Integer, Item> {}    // @MapKey 是 int，MK 用 Integer
@Repository
public class ItemLogs extends LogRepository<ItemLog> {}
```

启动时把实体仓库类和对应的 Mapper 传给 `repositories`，把日志仓库类和 Writer 传给 `logRepositories`。
GameData 负责创建实例，不会自行扫描类路径。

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
Items items = data.repository(Items.class);
ItemLogs logs = data.repository(ItemLogs.class);
GroupKeys owner = GroupKeys.of(id);
for (int slot = 0; slot < 2; slot++) {
    if (items.update(owner, slot, Item::addOne)) {     // 复用组键，跳过空槽位
        logs.insert(new ItemLog(id, slot, 1));
    }
}
...
data.close();                                            // 写完剩下的修改
```

## 实体

- **字段。** 既不是 static 也不是 transient 的实例字段都会保存，父类字段在前；不能是 final。字段的命名和存储方式由 Mapper
  决定，给它准备位置也是：MySQL 和 MongoDB 的 Mapper 默认在构建 GameData 时把表或集合缺的东西建出来，也可以设置成交给
  应用自己管。
- **无参构造器**可以是私有的。每个持久化的 `Map` 或 `Collection` 字段都必须初始化为并发集合，
  如 `Map<Integer, Long> items = new ConcurrentHashMap<>();`。List 可以用 `CopyOnWriteArrayList`，
  Set 可以用 `CopyOnWriteArraySet` 或 `ConcurrentSkipListSet`。`build()` 检查样本实例的实际字段值，
  包括继承的字段，以及构造时已经放进集合或 Map 值里的嵌套集合。
  也可以用 `ConcurrentHashMap.newKeySet()`。普通的 `map.keySet()` 无法在加载时添加元素，启动检查会拒绝它。
  未初始化、普通集合、只读集合都会让构建失败，抛出的 `IllegalArgumentException` 会指出字段和建议类型。
  `Collections.synchronized*` 包装类在遍历时仍需外部加锁，也无法通过检查。
  排序 Set 和 `newKeySet()` 先按列表解码，回填时由目标集合去重。排序 Map 通过并发哈希表中转，
  再按构造器指定的比较器排序。不同的键必须能用 `equals` 区分。比较器若把解码后的两个键合并，加载会报错。
  每层集合都要明确元素类型。默认映射会在准备阶段拒绝缺少泛型参数的集合和 `Map<String, Object>` 等
  元素类型为 `Object` 的字段。需要动态结构时，使用能恢复嵌套并发集合的字段级编解码器。
- **Key。** `@Id`、`@GroupKey`、`@MapKey` 字段是整数类型或 String，由应用分配（没有自增 id，因为插入是之后才写的），且永不
  修改。多个 GroupKey 或 MapKey 字段各需一个不同的 `order`：组 key 按这个顺序写成 `GroupKeys.of(a, b)`，map key 写成
  `MapKeys.of(a, b)`，即各值用 `':'` 连接。空字符串也保留位置，例如 `MapKeys.of("", "axe")` 返回 `":axe"`。
  多个 `@MapKey` 字段组成联合键时，`MK` 使用 `String`。
  建议在构造时指定键值，不公开键的 setter。更新回调改键会被拒绝，即使回调抛异常也会恢复原键，其他字段不回滚。
  内置 Mapper 写入登记时已校验的主键、分组键和槽位。回调临时改键不会改变之前插入的目标，也不会取消插入。
  普通字段仍在写入时读取。
  `@Id` 必须是非零整数或非空白字符串。传入 null、数值 0、空串或纯空白字符串会被拒绝。
  按需加载和预加载读到无效主键都会失败。分组键和 Map 键可以为 0。
  直接调用 Mapper 时，主键、各分组键的类型必须与字段装箱后的类型一致。
  `loadGroup` 返回了其他组的记录时，仓库拒绝加载整组，避免错误缓存或删除其他组的记录。
  `@MapKey` 的组内唯一性只由 `GroupRepository` 在内存中检查。同组插入重复键会抛出 `IllegalStateException`，
  加载时发现重复键会报 `DATA_LOAD_FAILED`。这个注解不要求数据库建立索引或唯一约束。
  `delete(entity)` 在内存中核对该组、该 Map 键对应的主键。同一槽位换成另一件道具后，重复删除旧道具不会影响新道具。

## 读取和修改

- **读取只碰内存。** 不在内存里的实体或组在请求的线程上加载，无论同时有多少线程在要都只加载一次：它们都等这一次加载，拿到
  同一批实例。请求的线程在等待数据库返回时会阻塞：在虚拟线程上没有问题（managame-runtime 的 Route 默认就是虚拟线程），绝不能
  在 Netty EventLoop 上调用。一组数据总是整组加载，读和写都一样。读取返回的数据是实时的，只用于读；修改实体和组要通过
  Repository。
- **读取多个 id 时逐个调用 `get(id)`。** 同一仓库内并发读取同一个 id 时共用一次成功的加载。不同的 id 如果都没命中缓存，
  可能各查一次数据库。加载失败后，下次读取可以重试。
- **已有键时优先按键修改。** 同一组的多个槽位复用一个 `GroupKeys`，逐个调用 `update(groupKey, mapKey, change)`。
  空槽位返回 false，跳过回调。这个方法和 `update(id, change)` 都会自动登记修改。直接修改实体后仍需调用 `update(entity)`。
  业务回调在缓存锁外执行。登记前若有其他线程因缓存过期重新加载，两种更新方式都会让缓存指向修改后的实例。
  分组插入和删除也会同步到重新加载的组。写入线程在写入时读取实体当时的状态。
- **保存的字节数组要整体替换。** 把 `byte[]` 交给实体后，后台写入或重试仍可能读取它。即使只改一个字节，也应赋一个新数组。
  集合里的字节数组同样遵守这条约定。调用方还要复用缓冲区时，先复制再赋值。
- **并发创建。** 如果其他调用者在 `getOrCreate` 的工厂执行期间先插入了同一 id，返回先插入的数据。
  如果缓存中记录的“不存在”已过期，按需加载的仓库会重新检查待写修改，必要时再查询数据库。
- **集合必须支持并发遍历。** 业务修改实体时，后台写入线程可能正在读取它，`putAll` 等批量操作的中间状态也可能被读到。
  加载时，`EntityField.set` 会拒绝解码器返回的普通集合。框架不会逐个扫描解码后的元素，
  自定义解码器和业务代码在赋值、添加嵌套集合时也要遵守这个约定。
- **同一实体或同一槽位的修改由业务串行执行。** 同一个组键和 Map 键确定一个槽位，即便先后占用它的实体 id 不同，
  对它的修改也要按顺序执行。`deleteGroup` 与该组的所有修改串行。例如把背包操作都放在玩家的 Route 上。读取可以并发。
- **每个任务都用 id 去 `get` 实体**，不要跨任务持有，例如存在会话对象里：超过 `cacheExpire` 没用到的实体会离开内存，之后的
  `get` 会加载出另一个实例，这时再改手里那个旧实例，就会把它替换掉，丢失在另一个实例上做的修改。
- **内存知道哪些行存在。** 对内存中已有的 id 调用 `insert` 会抛 `IllegalStateException`；对已知不存在的 id 调用 `update`
  会抛异常，调用 `delete` 则什么都不做。`get` 一个数据库里没有的 id 时会记住这一点，再次询问不会再查数据库。修改不在内存里的
  id 从不读取数据库。
- **离开内存。** 实体或组在 `cacheExpire`（默认 30 分钟）内无人访问就会自动过期。之后再读会重新加载，并把
  还没写入的修改叠加在数据库返回的结果上：用的是同一批实例，所以重新加载永远不会比内存里的数据旧。
- **整表常驻。** 给 `SingleRepository` 或 `GroupRepository` 的具体子类加 `@Preload`，和按需加载的仓库一起注册。
  `build()` 调用 Mapper 的 `loadTable` 整表读入，数据不会过期。
  内存里没有的 id 或组就是不存在，读取时不查库。`all()` 返回实时视图，只供读取。
  分组仓库的外层 Map 会反映组的新增和删除。删除组内最后一行时释放组，重新插入会创建新的组 Map。
  如果需要保留调用时有哪些组，可用 `Set.copyOf(items.all().keySet())`。
  如果 Mapper 不支持整表加载，或日志仓库标了 `@Preload`，构建会失败。

例如，公会表可以整个放进内存。把 `Guilds.class` 和 `Players.class` 一起传给 `repositories(mapper, types)`，
就能在启动时加载全部公会，玩家仍按 id 加载。

```java
@Repository
@Preload
public class Guilds extends SingleRepository<Long, Guild> {}
```

## 新数据免查库

开服时，几分钟内会创建成千上万个角色，每个角色都要向几十个 Repository 要自己的数据，而这些表里还没有它的任何一行。
按需读取时，SingleRepository 调用 `EntityMapper.load`，GroupRepository 调用 `EntityMapper.loadGroup`，两者都传入
`EntityType`。应用可以在真正的 Mapper 外面包一层自己的 Mapper，直接回答新角色的查询，省去这些数据库访问。
`DelegatingEntityMapper`（在 `cn.managame.data.spi` 包里）默认将所有调用转发给底层 Mapper。应用只需覆写 `load` 和
`loadGroup`。对于新角色，`get` 返回 null 并记住该 id 不存在，组从空开始，之后插入的数据照常写入。

```java
/** 按应用自己的约定：角色 id 的字段一律命名为 roleId。 */
final class NewRoleMapper extends DelegatingEntityMapper {
    private final Set<Long> newRoles;   // 创角时加入，十分钟后移除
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
- **只有确定数据库里没有这个 key 的数据时才回答"没有"。** 角色数据过期后，如果仍回答“没有”，重新加载的角色就会是空的，
  后续写入可能与数据库里已有的行冲突。新角色标记的有效期从创角时算起，必须短于 `cacheExpire`。
  这期间该角色的行只能由本进程写，否则会漏掉其他进程写入的行。
- 还有未写入修改的 key 会带着这些修改回来：Repository 把它们叠加在 Mapper 返回的结果上。
- 加载在请求的线程上执行，这期间要同一个 key 的其他线程都在等，所以覆写的方法要么用内存里的信息回答，要么把调用转下去。

## 写入

每隔 `flushInterval`（1 秒）一轮，写入自上一轮以来变化的数据：

- **新物品分配新 id。** 替换槽位中的物品时，删除旧物品，再用新 id 创建并插入新对象。
  只改数量等普通字段时，用 `items.update(owner, slot, Item::addOne)` 修改原对象，保持主键、组键和槽位不变。
- **同一行的多次修改在一轮内合并为一个操作**，写入时读取最新状态。插入后又更新，只写一次插入。插入后又删除，什么都不写。
  同组内先删除再插入同一 id，合并为 `DELETE_INSERT`。删除和插入使用不同 id 时，分别写入两条变更。
  更新一行等待删除的数据会在调用线程上抛异常。写入期间登记的修改留到下一轮。
  对替换期间登记的普通修改，替换成功时下一轮执行 `UPDATE`，替换被明确拒绝时下一轮执行 `DELETE_INSERT`。
- **不同类型并行写入**，每种实体同一时刻只由 `writeThreads`（4）个线程中的一个写入，因此同一行的修改按顺序写入。每种
  类型先写删除，所以一行可以使用同一轮里被删掉那行的唯一值。修改按 `batchSize`（500）分批交给 Mapper，每批只有一种操作。
  同组替换也遵守批次上限。一个组可以分到多个批次，保存失败或进程中途退出时，可能只有部分记录写入成功。
- **跨组转移**时，先从原组删除，再创建新对象、复制数据并插入目标组。新对象可沿用原 id，也可以分配新 id。
  各分段按同一轮次边界收集分组实体的插入和删除，目标组的插入不会抢在原组的删除之前。两个业务调用仍各自生效。
  角色名等业务唯一键的释放与复用由应用自行协调。
- **临时故障**由 Mapper 或 Writer 的 `isRetryable` 判断。立即按原操作重试一次，`INSERT` 仍是 `INSERT`。
  重试后仍是临时故障时，整批结束尝试。
- **明确拒绝的批次**拆成单行写入。单行仍被拒绝时交给 `DataErrorHandler`，其他批次继续保存。
- **结果未知**且重放可能造成重复或覆盖时，Mapper 或 Writer 抛出 `UnknownWriteResultException`。
  即使它被其他异常包装，或出现在 suppressed 异常、JDBC 异常链中，也优先于临时故障处理。
  整批逐条上报，跳过重试和拆批。应用补写前应先核对数据库。
- **最终失败的记录**每条上报一次并移出待写队列。整批都失败或重试判断本身抛异常时也这样处理。
  数据库长时间不可用可能丢数据。缓存保持原样。单行插入被明确拒绝后，写线程复用 Mapper 已有的主键核对结果。
  如果 Mapper 尚未核对，写线程调用 `EntityMapper.load` 查询。
  如果原行已存在或核对失败，当前 GameData 拒绝对该 id 的后续写入并抛出 `IllegalStateException`。
  应用核对冲突后重新构建 GameData 即可恢复。正常插入没有额外查询。可能已存在的单实体可以用 `getOrCreate`。
- **`flush()`** 立即写入待保存的实体修改，等待本轮结束。本轮有记录被放弃时抛
  `DataException`（`DATA_SAVE_FAILED`）。日志单独处理。
- **`close()`** 拒绝新修改，按相同策略保存待写数据。`shutdownTimeout`（默认 30 秒）到期后，正在执行的轮次和关闭轮次都停止发起新批次和重试，
  等待已发出的调用结束，将尚未尝试的记录逐条交给 `DataErrorHandler`。关闭期间有记录被放弃时抛出
  `DATA_SAVE_FAILED`，包括关闭前已经开始、在关闭期间才放弃的写入。之前已上报的失败不会重复计算。
  关闭前先停业务线程，关闭过程中插入的日志可能无法写入。关闭后仍可读取，纯写操作在查库前被拒绝。
  `getOrCreate` 仍可返回已有实体，缺失时会在调用工厂前拒绝创建。
- **崩溃**会丢失尚在内存中等待写入的修改。数据库变慢或发生故障时，积压可能超过一个 flush 间隔。

`DataErrorHandler` 收到一个 `DataFailure`：错误码（`DATA_SAVE_FAILED`，日志是 `DATA_LOG_SAVE_FAILED`）、实体类型、操作、
实体或日志，以及原因。实体不在内存或主键与登记值不一致时，传入登记时的主键。它一次只处理一个失败。它是必填的，没有设置时 `build` 抛
`IllegalStateException`：只记日志等于丢掉数据，所以要存到之后还能重写的地方，例如本地文件。

## 日志

`LogRepository` 的队列最多容纳 `logQueueCapacity` 条日志（默认 100,000 条），包括正在写入的批次。每轮按插入顺序分批交给 `LogWriter`。重试期间保留原来的顺序和队列容量，处理完再写后续批次。队列满时
（例如目的地不可用期间），`insert` 返回 false 并把日志交给 `DataErrorHandler`。日志从不读回，所以可以是任意类，包括 record，
读取哪些内容由 Writer 决定。日志插入后不要再修改。

日志和实体分开写入：日志有自己的轮次（同样每个 `flushInterval` 一轮），在自己的线程 `game-data-log` 上一种接一种地写。日志
目的地变慢或连不上（例如日志服务超时）时，既不会拖慢实体的写入轮次，它的失败也不会让 `flush()` 失败；`flushLogs()` 立刻
写入日志，有失败时抛 `DataException`（`DATA_LOG_SAVE_FAILED`）。`close()` 在各自的线程上同时写实体和日志，谁也不占用对方的
`shutdownTimeout`。

日志和实体的重试规则相同。HTTP 请求超时且服务端可能已追加日志时，若无法安全重放，应抛出
`UnknownWriteResultException`。例如，下面的 Writer 识别 HTTP 503 后会立即整批重试一次。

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
| `managame.data.changes.write_failures` | counter | 失败的写入次数，包括失败的整批、重试和拆批后的单次写入 |
| `managame.data.changes.dropped` | counter | 被放弃并交给 `DataErrorHandler` 的修改：处理器不保存就丢了 |
| `managame.data.cache.entries` | gauge | 内存里的实体数（GroupRepository 为组数），含记住"不存在"的 id |
| `managame.data.cache.hits`、`managame.data.cache.misses` | counter | 从内存读到的次数，和没读到的次数 |
| `managame.data.cache.loads`、`managame.data.cache.load_failures` | counter | 缓存加载成功和抛异常的次数，包含无需访问数据库的加载 |
| `managame.data.cache.load_nanos` | counter | 缓存加载的总耗时，包含加载失败的耗时 |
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
`prepare(EntityType)`，Mapper 可通过 `type.preloaded()` 判断加载方式。整表常驻的 Repository 还会调用 `loadTable`（默认抛异常，让 build 失败）。按需读取用 `load` 或
`loadGroup`。写入用 `write(type, operation, batch)`。删除时使用 `change.id()`。编码字段用 `change.value(type, field)`，
仓库登记的变更会返回登记时的主键、分组键和 Map 键，普通字段仍从当前实体读取。
`EntityType` 列出要保存的字段和键，并能创建新实例。`EntityField` 提供 Java 字段、读写方法和解码类型 `valueType()`。
准备映射时，`initialClass()` 返回字段初始值的实际类，未初始化的引用返回 null。`primitiveDefault()` 返回基本类型的装箱默认值，
引用类型返回 null。这些信息都来自同一个样本实例。
构建时先检查全部实体和仓库，再依次准备日志 Writer、实体 Mapper，最后预加载。
按需加载同一组时发现重复主键会报 `DATA_LOAD_FAILED`，整表预加载还会检查跨组重复。后续 Mapper 准备失败时，之前已执行的建表操作仍可能保留。
`valueType()` 在构建时解析集合继承链的泛型参数。自定义子类会按并发集合基类解码，
再通过 `EntityField.set` 把内容填入构造器初始化的子类实例。
嵌套的 `Map`、`List`、`Set` 接口分别按 `ConcurrentHashMap`、
`CopyOnWriteArrayList`、`CopyOnWriteArraySet` 解码。例如 `Map<String, List<Long>>` 中的值会解码为 `CopyOnWriteArrayList<Long>`。

一批在一个事务里写，或者每个实体都幂等地写，确保失败后可以安全重试。两个内置 Mapper 在 UPDATE 缺行时都会报错。
新增请使用 `insert`，由应用分配唯一 id。有序 INSERT 可以通过 `InsertFailureException` 告知写线程开头已确认成功的行数，
并提供原始编码用于重试。明确拒绝时只对未确认的行逐条写入，期间登记的新修改留到下一轮。
单行插入被拒绝后，已经核对主键的 Mapper 可用 `InsertFailureException(cause, idCheck, retryCheck)` 只重试读取。
`IdCheck.PRESENT` 和 `FAILED` 会阻止后续写入该 id，`ABSENT` 允许继续使用。原构造方法仍由写线程负责核对。
`isRetryable` 的默认规则是
`RetryableFailures.isRetryable`，检查通用 JDBC 异常、网络异常与超时，包括异常链和被抑制的异常。
各数据库适配器补充自己的错误码和驱动异常。以前依赖默认规则识别 MySQL 错误码或 MongoDB 异常类名的自定义 Mapper，
现在需要自行判断，或把判断交给相应的数据库 Mapper。可通过 `RetryableFailures.isRetryable(failure, predicate)` 在同一次遍历中应用自己的规则。
无事务时应按 id 幂等写入最终值，累加操作在重放时可能重复生效。

想改变现有 Mapper 对某些调用的处理时，继承 `DelegatingEntityMapper` 把它包起来，而不是重写一个 Mapper：它把每个调用都
转下去，包括 `isRetryable` 和 `loadTable`，应用只覆写自己要回答的那几个，见[新数据免查库](#新数据免查库)。

## 配置

| 设置 | 默认值 | |
| --- | --- | --- |
| `repositories(EntityMapper, Collection)` | | 实体 Repository 及保存它们的 Mapper |
| `logRepositories(LogWriter, Collection)` | | 日志 Repository 及写它们的 Writer |
| `flushInterval` | 1 秒 | 两轮写入的间隔 |
| `batchSize` | 500 | 每批的修改或日志数 |
| `writeThreads` | 4 | 同时写入的实体类型数；日志有自己的线程 |
| `cacheExpire` | 30 分钟 | 未使用的实体或组在内存里保留多久 |
| `shutdownTimeout` | 30 秒 | 关闭时允许发起写入的时间 |
| `logQueueCapacity` | 100,000 | 每个 LogRepository 最多等待的日志数 |
| `errorHandler` | 必填 | 接收被放弃的数据，由应用保存 |
| `metrics` | `Metrics.noop()` | Repository 上报指标的去处，见[指标](#指标) |

`build` 在启动任何东西之前读取所有实体类，并让每个 Mapper 和 Writer 做准备：类不合适抛 `IllegalArgumentException`，缺少
设置抛 `IllegalStateException`，Mapper 或 Writer 准备时抛出的异常原样抛出。加载失败抛 `DataException`（`DATA_LOAD_FAILED`）。

## 线程

业务线程读取、加载不在内存的数据并登记修改；一个名为 `game-data` 的线程发起实体的每一轮并清除过期的条目，`game-data-write-N`
线程写入一轮里的各种实体，`game-data-log` 线程按自己的轮次写日志。
每种类型按 64 个分段加锁。每组直接保存第一条待写修改，第二个不同 id 发生变化时才创建组内变更表。
收集修改期间发生分组插入或删除时，业务线程只为当前组保留本轮的修改，其余组由写线程收集。数据库读写期间不持有分段锁。

## 日志

经 `System.Logger` 输出，可以接任意日志实现，见工作区 README。

| Logger | 内容 |
| --- | --- |
| `cn.managame.data` | INFO：GameData 启动（Repository 数量、写入间隔与写线程数）、每张整表常驻的表读入的行数与耗时、关闭完成。DEBUG：每个 Repository、每轮有内容的写入（写入数、丢弃数、耗时）。WARNING：当场重试及其原因。ERROR：写入轮次或 DataErrorHandler 出错。 |

## 构建与测试

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

先安装 managame-common。测试运行在一个内存版的 `EntityMapper` 上，它表现得像数据库一样（保存行的副本，一批要么全写要么
不写，拒绝重复 id 和更新不存在的行），并能模拟连不上、确认丢失和拒绝坏数据。覆盖：
- 写入插入、更新和删除；只加载一次并保留实体；记住不存在的 id；
- 一行改多次只写一次，插入后删除不写，删除后插入被替换；
- 分组：加载、修改、多字段的 key，过期的组带着未写入的修改回来，带着原 id 挪到另一个槽位或另一个组的物品回到它现在
  所在的位置，同组替换按批次上限拆分，明确拒绝时逐条保存；
- 多个线程同时要同一个 id 或组时只加载一次；不用的条目离开内存，过期的实体以同一个实例带着未写入的修改回来；
- 加载失败后，下次读取同一 id 时重新加载。
- 统计：等待、写入、失败和放弃的修改，缓存的命中、未命中和加载，日志的排队、拒绝和写入；
- 整表常驻：build 时读入整表、之后读取从不查库，`all()`，修改照常写入，不受 `cacheExpire` 影响，没有 `loadTable` 的 Mapper 让 build 失败；
- 日志写入顺序、重试时的队列容量、队列满时拒绝、日志故障期间实体照常写入。
- 临时故障立即重试、坏行隔离、提交结果未知、插入过程中的新修改，以及主动刷新和关闭时的失败上报。
- 包在 Mapper 外面的 Mapper（`DelegatingEntityMapper`）：新角色的 `get`、`getOrCreate` 和组都不读数据库，其他
  角色、不按角色存的类型照常读库，角色不再算新之后重新读库，缓存过期时未写入的修改不丢，没有覆写的调用原样转下去；
- 构建时拒绝不合适的类和注册，原样抛出 Mapper 的异常，以集合传入 Repository；
- 业务线程修改玩家和物品的同时，每隔几毫秒写入一轮。
