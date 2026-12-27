[English](README.md) | 中文

# managame-data-mysql

把 [managame-data](../managame-data/README.zh-CN.md) 的实体和日志存进 MySQL：`MysqlEntityMapper` 用于 SingleRepository
和 GroupRepository，`MysqlLogWriter` 用于 LogRepository。依赖 managame-data 和 JDK 自带的 JDBC；驱动和连接池由应用提供。

```java
DataSource dataSource = ...;   // 经连接池，URL 带上"驱动设置"一节的参数
GameData data = GameData.builder()
        .repositories(new MysqlEntityMapper(dataSource, json), List.of(Players.class, Items.class))
        .logRepositories(new MysqlLogWriter(logDataSource, json, ZoneId.of("Asia/Shanghai")), List.of(ItemLogs.class))
        .errorHandler(failures::save)
        .build();
```

## 表

```java
@Table(name = "player")
public class Player {
    @Id private long id;
    private String name;
    @Column(name = "lv") private int level;                         // 列名另取
    private Map<Integer, Long> items = new ConcurrentHashMap<>();   // JSON 列
    Player() {}
}
```

- 实体或日志需要 `@Table(name)`。每个要保存的字段是一列，列名是字段名的下划线形式（`configId` 是 `config_id`），或由
  `@Column(name)` 指定。注解在 `cn.managame.data.mysql.annotation` 包里，Mapper、`JsonCodec` 和 `ColumnCodec` 在
  `cn.managame.data.mysql`。
- 基本类型及其包装类、String、char、byte[] 各占一列。其他类型（集合、Map、对象、枚举）通过交给 Mapper 或 Writer 的
  `JsonCodec` 存成 JSON 列，`JsonCodec` 由应用提供，例如用 Jackson 实现。解码器接收 `EntityField.valueType()` 选择的类型，
  例如 `Scores extends ConcurrentHashMap<String, Integer>` 会先解码为 `ConcurrentHashMap<String, Integer>`，
  再由 `EntityField.set` 填入初始化好的 `Scores` 实例。
  排序 Set 和 `newKeySet()` 先按列表解码。排序 Map 先解码成 `ConcurrentHashMap`，再按实体的比较器排序，
  不同键必须能用 `equals` 区分。默认 JSON 映射要求各层集合都有明确的元素类型。
  `Map<String, Object>` 等动态字段可以指定 `ColumnCodec`，由它恢复每层并发集合。
- 实体和日志表的 Map 和集合字段都要用并发集合初始化。未初始化、普通集合、只读集合和同步包装类都会让构建失败。
  自定义 `JsonCodec` 或 `ColumnCodec` 给集合字段返回普通集合时，加载失败，该行不会进入缓存。
  对于大列表，解码器可以先读到临时列表，再一次性构造 `CopyOnWriteArrayList`。
  `ConcurrentHashMap` 无法接收 null 值，升级前请检查已有 JSON。
  单个字段可以指定自己的 codec，见[按自己的方式存字段](#按自己的方式存字段)。
- 编码 `CopyOnWriteArrayList` 时要用迭代器遍历。先读 `size()` 再按下标取值，期间发生 `clear()` 就可能越界。
  [Jackson 示例](src/test/java/cn/managame/data/mysql/Fixtures.java) 给应用的 `ObjectMapper` 注册了使用迭代器的序列化器，
  对嵌套列表也生效。
- 列是 NULL 时，字段保留实体构造器给的值；所以给类加一个字段后，之前存的行读出来，这个字段和新建实体时一样。
- 类没有 `@Table` 时构建失败并抛 `IllegalArgumentException`，有 JSON 字段却没有 codec 抛 `IllegalStateException`。

## 自动建表

构建 GameData 时，`MysqlEntityMapper` 会把实体的表缺的东西建出来，所以新增一个实体类、或给类加一个字段，都不用手写 SQL：

- **表**：没有就建，`@Id` 列作主键。
- **新增字段的列**通过一条 `ALTER TABLE ... ADD COLUMN (...)` 一起添加，`@Id` 除外。
  新增分组键或槽位时，历史数据归属由应用处理。
- **普通字符串列自动扩容**。例如，无索引的普通 String 字段从 `@Column(type = "VARCHAR(64)")`
  改成 `@Column(type = "VARCHAR(1024)")` 或 `@Column(type = "TEXT")`，下次启动时会扩容原来的 `VARCHAR(64)` 列。
- **分组查询索引**只包含 `@GroupKey` 列，按注解指定的顺序建普通索引。已有索引以全部组键列开头时直接复用。
  只有按需加载的分组仓库需要此索引。`@Preload` 跳过分组索引检查和创建，仍会校验主键并保留已有索引。

已有表的 `@Id` 列必须为 `NOT NULL`，并在完整的 id 列上单独建主键或唯一键。只有复合唯一键或字符串前缀唯一索引都不符合要求。
缺少 id 列、id 允许为空、缺少独立唯一约束或无法读取索引信息时，构建会报 `DATA_LOAD_FAILED`，设置 `createMissing(false)` 时也一样。
升级前请先为每行补齐唯一 id 并建立约束。

升级前也要把 `@GroupKey`、`@MapKey` 列设为 `NOT NULL`。实体表和日志基表中，所有 Java 基本类型字段都要有非 NULL 的
`DEFAULT`，包括数值主键、分组键和 Map 键。新增列优先使用 `@Column(defaultValue = ...)`，否则取无参构造器的值。
已有列只检查是否有非 NULL 默认值，允许与构造值不同。缺少默认值时，即使设置 `createMissing(false)` 也会启动失败，
框架会保留已有默认值。

数值主键的 `DEFAULT 0` 只用于表结构占位。包括直接执行 SQL 在内，插入时都应显式指定有效主键。
加载时会逐行拒绝零主键和空白主键。按需加载的表不会在启动时扫描所有数据，请在升级前清理这些记录。

启动时检查 `@Id`、`@GroupKey` 和 `@MapKey` 的列类型，设置 `createMissing(false)` 时仍会检查。
整数键需要能覆盖 Java 类型范围的有符号整数列，例如 `long` 对应 `BIGINT`，`int` 对应 `INT` 或 `BIGINT`。
字符串键需要变长文本列，避免数字转换把 `'1'` 和 `'01'` 合并。
类型不兼容时构建报 `DATA_LOAD_FAILED`。升级前请先迁移不兼容的键列，Mapper 不自动转换键列。

字符串类型的 `@Id` 和 `@GroupKey` 默认使用变长列和 `utf8mb4_0900_bin` 排序规则，区分大小写、重音和尾随空格。
使用字符串查询键的 MySQL 服务器需要支持该规则。已有列不符合时构建失败，由应用迁移表结构。普通文本列不受影响。

`@MapKey` 作为每组内存 Map 的键，用于组内查找。Mapper 保存字段值，不为它建索引或检查唯一性。
旧版本创建的复合唯一索引仍然生效。如需取消该约束，请在迁移表结构时先建普通组键索引，再删除旧唯一索引。

Mapper 以 INFO 记录表结构变更，保留不再有字段对应的列。新列按下表创建。

| 字段 | 列 |
| --- | --- |
| long、int、short、byte | `BIGINT`、`INT`、`SMALLINT`、`TINYINT` |
| boolean、double、float、char | `TINYINT(1)`、`DOUBLE`、`FLOAT`、`CHAR(1)` |
| String | `VARCHAR(255)` |
| byte[] | `MEDIUMBLOB` |
| 存成 JSON 的字段 | `MEDIUMTEXT`：不用考虑长度，写入也比 MySQL 的 `JSON` 类型快，见[驱动设置](#驱动设置) |
| 有 `ColumnCodec` 的字段 | codec 的 `columnType()` |

- **key 和基本类型的列是 `NOT NULL`**，其他列可以是 NULL。
- **基本类型的列，默认值取无参构造器给字段的值**，所以给类加上 `int level = 1`，之前存的行里它就是 1。
- **`@Column` 可以为单个字段另行指定**，每个属性都可以不写：

```java
@Column(type = "VARCHAR(64)") private String name;                        // 列的类型
@Column(type = "JSON") private Map<Integer, Long> items = ...;            // MySQL 的 JSON 类型，用于要在库里按内容查询的字段
@Column(defaultValue = "'none'") private String title;                    // 列的 DEFAULT，按 SQL 的写法
@Column(name = "lv", type = "SMALLINT", defaultValue = "1") private int level;
```

Mapper 只把显式声明的 `@Column(type = ...)` 与数据库实际列类型比较。支持加长 `VARCHAR(n)`，也支持沿
`VARCHAR → TEXT → MEDIUMTEXT → LONGTEXT` 升级，可以跨级。声明与已有容量相同或更小时不改列，版本回退也不会缩短列。
其他类型、未指定类型时的默认 `VARCHAR(255)`、键列、索引列、生成列和日志表都不参与扩容。
MySQL 对同一张表的所有扩容只执行一条 `ALTER TABLE`，保留原数据、可空性、默认值、字符集、排序规则和注释。

`VARCHAR` 转 `TEXT` 会重建表，期间会阻塞写入。大表建议在部署前安排迁移，避免不同版本的应用同时修改同一张表。

应用可以设置 `createMissing(false)` 关闭自动创建和扩容，自行管理表结构。这时缺表或缺列会导致构建失败并抛出
`DataException`（`DATA_LOAD_FAILED`）。按需加载的分组表缺少组键索引时记一条 WARNING。
开启自动建表和扩容时，账号权限不足也会导致构建失败。两种模式下，JDBC URL 没带 `rewriteBatchedStatements=true` 都会记一次 WARNING。

```java
MysqlEntityMapper mapper = MysqlEntityMapper.builder(dataSource).json(json).createMissing(false).build();
```

日志表不会自动建：日志类的表由应用创建，`MysqlLogWriter` 和以前一样，在构建时检查它的列能不能读。

## 按自己的方式存字段

按规则会存成 JSON 的字段，或者应用想用别的列类型存的字段，可以给它一个 `ColumnCodec`：列的类型、JDBC 绑定的值，以及
从列里读出的字段值。

```java
/** 枚举按名字存。 */
record EnumAsName(Class<? extends Enum<?>> type) implements ColumnCodec {
    public String columnType() { return "VARCHAR(32)"; }
    public Object encode(Object value) { return ((Enum<?>) value).name(); }
    public Object decode(ResultSet resultSet, int index) throws SQLException {
        String name = resultSet.getString(index);
        return name == null ? null : Enum.valueOf((Class) type, name);
    }
}

MysqlEntityMapper mapper = MysqlEntityMapper.builder(dataSource)
        .json(json)                                              // 没有 codec 又不是标量的字段，仍然由它存
        .columnCodecs(field -> field.type().isEnum() ? new EnumAsName((Class<? extends Enum<?>>) field.type()) : null)
        .build();
```

- **所有字段共用一个函数**，构建 GameData 时对每个实体类型的每个字段问一次。它拿到的是 `EntityField`：字段名、类型，
  以及可以用来读应用自己注解的 Java 字段，按哪一个判断都行。返回 null 表示这个字段按规则存。
- **`@Id`、`@GroupKey` 和 `@MapKey` 字段**始终按原值保存，不使用自定义 codec。
- **`decode` 返回 null**（列是 NULL）时，字段保留构造器给的值。
- codec 会被写入线程和加载线程同时调用。`MysqlLogWriter` 只按规则存日志。

## 读实体

每张表的 SQL 在 prepare 时生成。`load` 和 `loadGroup` 各用一条 SELECT。标有 `@Preload` 的仓库在启动时通过
`loadTable` 用一条 SELECT 读取整张表。
批量删除、核对 id 和关联更新在启动时预生成 1 到 100 行的 SQL，写入时直接按行数选取。
例如 133 行在同一事务内使用 100 行和 33 行两条语句，只绑定实际数据。

## 写实体

- **每批一个事务**。语句被拒绝时先回滚，再拆批重写。提交确认丢失时，数据库可能已提交。
  提交结果未知时逐条上报 `UnknownWriteResultException`，跳过重放和拆批。连接代理在 `commit()` 中抛出运行时异常也按此处理。
  确认提交成功后，恢复自动提交或关闭连接失败只记录告警。
  重试时保留原操作，插入仍按插入执行。替换时在同一事务内先执行所有删除，再插入新行。
  同组替换也按 `batchSize` 分批。应用如果在组键和槽位上建了唯一索引，换位跨批次或拆成单行重试时可能发生唯一键冲突。
- **INSERT** 使用 JDBC 批处理。开启 `rewriteBatchedStatements=true` 后，驱动可以把插入合并成多行语句。
- **UPDATE** 只修改已有行的可变列。新增使用 `insert`。缺行会导致整批回滚，写线程逐行重试并将失败记录交给 `DataErrorHandler`。
  MySQL 8.0.19 及以上版本对 int 或 long 主键使用 [VALUES ROW](https://dev.mysql.com/doc/refman/8.0/en/values.html)
  按 id 关联更新，每条语句处理 2 到 100 行。单行使用 `UPDATE ... WHERE id = ?`。
  不支持关联更新时，对单行 SQL 使用 JDBC 批处理。更新数为零或不确定时，在同一事务中核对 id，值未变化也算成功。
  只核对一个 id 时只绑定一个参数，批次失败后拆成单行处理时也一样。
  只有键字段的实体跳过行编码，直接校验 id 并检查记录是否存在。待写批次可能保留原数组，更新 `byte[]` 时要整体替换。
- **DELETE** 按单个 id 删除，或用每条最多 100 个 id 的 `IN` 语句分批删除。
- 启动时通常每张表只读取一次索引元数据。更改索引后要重新构建 Mapper。
- **哪些失败会重试。** 提交前根据 JDBC 异常类型识别连接失败、超时和事务回滚，原批次立即重试一次。
  提交时只有 `SQLTransactionRollbackException` 允许重试。驱动仅返回普通 `SQLException`（如部分只读故障）
  时不按临时故障重试，若发生在提交时则上报结果未知，禁止重放。表结构通过元数据检查。
  明确拒绝的批次拆成单行写入。最终失败的记录在本轮交给 `DataErrorHandler`。
  `MysqlLogWriter` 也遵循这套规则，避免因提交回执丢失而重复追加日志。
- 连接池要大于 GameData 的 `writeThreads` 加上同时进行的加载数。

## 驱动设置

以下为原 upsert 实现使用同机 MySQL 9.7 的历史测量结果，每轮修改 1,000 行，用的是 managame-benchmark 的 `mysqlserver` 基准：

| URL 参数 | 作用 |
| --- | --- |
| `rewriteBatchedStatements=true` | 驱动可以将一批 INSERT 合并成一条多行语句 |
| `cachePrepStmts=true&prepStmtCacheSqlLimit=1000000` | 驱动缓存每条语句的解析结果，列多的表语句会超过默认的 256 个字符上限：写入线程的 CPU 降了三分之二，分配降了 40% |
| `prepStmtCacheSize=250` | 给每张表的语句都留出缓存位置 |
| `useServerPrepStmts=true` | 服务器也缓存语句：每秒行数不变，客户端开销更少，例如 JSON 背包每行从 7.0 µs、7.7 KB 降到 3.0 µs、4.9 KB |
| `useLocalSessionState=true` | 连接已有的设置不再重复发送 |

全部打开后，每轮每秒写入 40,000 个修改过的玩家（10 列）、50,000 个道具或插入加删除、21,000 个带 50 项 JSON 列的背包。

- **JSON 字段的列类型。** 除非要在数据库里查询 JSON 内部，优先用 `TEXT`（或 `MEDIUMTEXT`），不用 MySQL 的 `JSON` 类型：
  写入 `JSON` 列的每个值 MySQL 都要解析并转换。更新一个 50 项的文档，`JSON` 列约每秒 21,000 行，`TEXT` 列 30,000 到 38,000 行。
- **读取**每次一个往返：冷加载一次 `get` 约耗客户端 40 µs CPU、14 KB，和驱动单独执行一条 SELECT 的开销相当。
- **TLS。** 服务器支持时驱动会用 TLS（`sslMode=PREFERRED`），每次查询约多 8 µs；在不需要加密的网络里，`sslMode=DISABLED`
  可以省掉这部分。

## 写日志

```java
@Table(name = "item_log")
public class ItemLog {
    private long playerId;
    private int configId, delta;
    @PartitionKey(type = PartitionType.DAY) private long createdAt;   // 毫秒时间戳：item_log_20261031
    ItemLog() {}
}
```

- 日志类遵守实体的规则（字段不能是 final、有无参构造器），但没有 key。
- `@PartitionKey` 用于分表：VALUE 直接用整数或 String 字段作为后缀，DAY、MONTH、YEAR 把毫秒时间戳按 Writer 的分区时区
  （默认 UTC）格式化。同一批内，时间戳仍在当前分表的本地日历区间时复用分表，允许乱序写入。
  `VALUE` 按字段原值归组，每批只为每个分区生成一次表名。准备新分表前，Writer 先校验整批后缀
  （仅限英文字母、数字和下划线）和完整表名长度（最多 64 个字符）。
  首次写入分表前，Writer 通过 JDBC 元数据核对完整表名。缺表时在事务外用
  `CREATE TABLE IF NOT EXISTS ... LIKE` 基表创建。后续批次复用已准备的 SQL，运行期间请保留仍在写入的分表。
- 一批日志一个事务，不管它们分到几张分区表。
- 没有 `@PartitionKey` 时，启动时生成 INSERT 语句，每批日志直接写入基表。

## 日志

`cn.managame.data.mysql` 经 `System.Logger` 输出。INFO 记录建表、加列、文本列扩容、创建组键索引和新建日志分表。
WARNING 记录 JDBC URL 没带 `rewriteBatchedStatements=true`，以及不建表的 Mapper 发现按需加载的分组表在组键列上没有
索引。写入轮次与失败由 managame-data 的 `cn.managame.data` 记录。

## 构建与测试

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

先安装 managame-common 和 managame-data。测试通过 GameData 运行在 MySQL 模式的 H2 上，这是一个真正的内存数据库，覆盖：带
JSON 列的行，JSON 加载成初始化时的集合，整表常驻，批量删除和更新，分组以及先删后插使唯一的格子
可以复用，普通组键索引下的跨批次换位，唯一键冲突时回滚，坏行丢弃而其他照常写入，
数据库拒绝连接后立即重试，最终失败逐条上报，提交结果未知时避免重复写入，更新已不存在的行时报错，构建时拒绝不合适的映射，
为没有表的实体建表，为之后新增的字段加列、之前存的行读出构造器的值，只为组键列建普通索引、表上已有的组键索引保持原样，
被告知不动表的 Mapper 什么都不建，字段按应用的 codec 存，列按注解创建，以及按分区
时区切分的按天分区日志在一批里写入。提供一个可以丢弃的库时，`MysqlIntegrationTest` 会在真实 MySQL 上运行：

```bash
MANAGAME_DATA_MYSQL_URL=jdbc:mysql://127.0.0.1:3306/scratch?rewriteBatchedStatements=true
MANAGAME_DATA_MYSQL_USER=... MANAGAME_DATA_MYSQL_PASSWORD=...
```
