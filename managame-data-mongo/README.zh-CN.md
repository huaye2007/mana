[English](README.md) | 中文

# managame-data-mongo

把 [managame-data](../managame-data/README.zh-CN.md) 的实体存进 MongoDB：`MongoEntityMapper` 用于 SingleRepository 和
GroupRepository。依赖 managame-data 和 MongoDB 同步驱动。日志由应用用任意 `LogWriter` 自己决定写到哪里。

```java
MongoDatabase database = MongoClients.create("mongodb://127.0.0.1:27017").getDatabase("game");
GameData data = GameData.builder()
        .repositories(new MongoEntityMapper(database), List.of(Players.class, Mails.class))
        .errorHandler(failures::save)
        .build();
```

## 集合

```java
@Collection(name = "player")
public class Player {
    @Id private long id;                                            // 存为 _id
    @Field(name = "nick") private String name;                     // 字段名另取
    private Map<Integer, Long> items = new ConcurrentHashMap<>();   // 存为文档
    Player() {}
}
```

- 实体需要 `@Collection(name)`；没有时 `prepare` 抛 `IllegalArgumentException`。`@Id` 存为 `_id`，其他要保存的字段名是字段名
  的下划线形式，或由 `@Field(name)` 指定。注解在 `cn.managame.data.mongo.annotation` 包里，Mapper 在 `cn.managame.data.mongo`。
- 集合和 Map（key 为 String、Integer 或 Long）存为由元素组成的数组和文档。byte 和 short 存为 int32，读取时遇到小数或超出范围的值会报错。
  float 和 char 分别存为 double 和 string。其他类型按数据库的 codec registry 处理，应用在那里注册自己的类。
  long、int、boolean、double、String、byte[] 如果用的是驱动自带的 codec，就直接转成对应的 BSON 值，不需要 codec 外面那层
  writer 和文档；应用为这些类注册了自己的 codec 时，照样走它的 codec。单线程循环计时、不连服务器：十个这类字段加一个
  二十项 long 的 map 的实体，编码约 0.7 微秒、3.4 KB（经过 codec 时是 2.5 微秒、18 KB），解码约 0.9 微秒、1.5 KB（原来是
  2.7 微秒、17.6 KB）。
- 文档中不同的键转成 Integer 或 Long 后相同（例如 `"01"` 和 `"1"`）会导致加载失败。String 键保留这两项。
- 每个 Map 和集合字段都要用并发集合初始化。未初始化、普通集合、只读集合和同步包装类都会让构建失败。
  解码时保留初始集合类型，包括 `ConcurrentHashMap.newKeySet()` 和固定泛型参数的子类，
  如 `Scores extends ConcurrentHashMap<String, Integer>`。
  排序 Set 和 `newKeySet()` 先按列表解码。排序 Map 通过并发哈希表中转，再按实体构造器指定的比较器排序。
  比较器若合并解码后的两个键，加载会报错。启动检查要求每层集合都明确元素类型，
  缺少类型参数或以 `Object` 为元素的字段应改成 `Map<String, List<Long>>` 等明确类型。
- 嵌套的 `Map`、`List`、`Set` 接口分别按 `ConcurrentHashMap`、`CopyOnWriteArrayList`、`CopyOnWriteArraySet` 解码。
  `ConcurrentHashMap` 不接受 null 值，读取到这样的条目会报错。
  解码写时复制列表和集合时先收集元素，再一次性加入，避免每个元素触发一次复制。
- 文档的 `_id` 缺失、为 null、数值 0 或空白字符串时，加载失败。`@GroupKey` 和 `@MapKey` 可以为 0，
  缺失或为 null 时解码失败。升级前请补齐旧文档的键。普通字段缺失时保留构造器给的值。
  Map 或集合字段本身为 BSON null 时也保留初始化的并发集合。
  集合内部的元素仍按各自的类型解码。

## 自动建索引

按需加载的分组仓库在构建时按注解顺序为 `@GroupKey` 字段建立普通索引。
标有 `@Preload` 的仓库跳过分组索引的查询和创建，保留已有索引。
如果已有索引以全部组键字段开头，Mapper 会直接复用。部分索引和稀疏索引无法覆盖所有组，不计入判断。
建索引时 `cn.managame.data.mongo` 记录 INFO。设置 `createMissing(false)` 后，缺少可用索引时只记录 WARNING。

`@MapKey` 作为每组内存 Map 的键，用于组内查找。Mapper 保存字段值，不为它建索引或检查唯一性。
旧版本创建的复合唯一索引仍然生效。如需取消该约束，请在迁移时先建普通组键索引，再删除旧唯一索引。

```java
MongoEntityMapper mapper = MongoEntityMapper.builder(database).createMissing(false).build();
```

## 读取

`load` 按 `_id` 查文档，`loadGroup` 按分组字段查。标有 `@Preload` 的仓库在启动时用 `loadTable` 读出全部文档。
分组和整表读取都会在结束时关闭游标，解码失败也一样。

## 写入

数据库必须确认写入。使用 `WriteConcern.UNACKNOWLEDGED`（`w=0`）时，Mapper 构造器和 Builder 的
`build()` 都会在访问集合前抛出 `IllegalArgumentException`。

每次更新都会编码完整文档。大背包每轮只改少量物品时，可以用 `GroupRepository` 每件物品保存一个文档。
缓存未命中时仍加载整组。

无事务的批量写入可能在部分文档已保存后中断。每个操作都按 id 幂等写入，数据错误可以拆成单条重放，
幂等批次遇到临时故障可以立即重试。整文档替换只写映射的字段，旧版本服务回写时可能移除新版本增加的字段。

| 操作 | 写法 |
| --- | --- |
| INSERT | 批量插入。单条遇到重复键时，文档完全一致视为重放成功，内容不同则报错并保留原文档 |
| DELETE_INSERT | 替换这个 `_id` 的文档，不存在就创建 |
| UPDATE | 替换这个 `_id` 的文档；匹配到的文档数少于这批的条数时失败 |
| DELETE | 单条按 `_id` 调用 `deleteOne`，多条用 `$in` 调用 `deleteMany` |

应用负责分配唯一 id。有序 INSERT 在中途失败时，如果服务端确认了开头连续写入的文档，写线程会把这些文档计入成功，
只对剩余记录逐条写入。写确认错误不能证明开头的文档已成功。临时故障允许立即整批重试一次。
重试复用本次插入最初编码的 BSON，插入期间登记的新修改由下一轮写入。

单条插入遇到重复键时，Mapper 按 `_id` 读取文档，与首次编码的 BSON 比较。读取遇到临时故障且还有重试机会时，
只重试读取。文档完全相同视为成功。文档不同或最终核对失败时，当前 GameData 会拒绝该 id 的后续写入。
如果其他唯一索引拒绝了插入，但已确认该 id 不存在，本次仍上报失败，该 id 可以继续使用。写线程复用核对结果。

默认 BSON 编码保留 `byte[]` 引用。更新时要替换整个数组。调用方还要复用 `bytes` 时，可以写
`players.update(id, p -> p.avatar = bytes.clone())`。原地修改旧数组可能改变重试时的文档内容，导致重复主键冲突。

替换按 id 逐文档原子写入，仍遵守 `batchSize`。升级时请从 Builder 调用中移除 `.transactions(client)`。
Mapper 不再开启多文档事务。默认普通组键索引支持单机换位。应用自建的组键与槽位联合唯一索引可能导致同批换位也失败。
UPDATE 匹配的文档不足时逐条重试，将缺失的文档交给 `DataErrorHandler`。

## 构建与测试

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

先安装 managame-common 和 managame-data。测试在不需要服务器的情况下覆盖各种字段的编码和解码、保留初始化时的集合类、存成另一种类型的值按驱动的方式读出、应用为驱动已有 codec 的类注册的
codec 会被用到，以及拒绝
没有 `@Collection` 的类。提供地址时（`MANAGAME_DATA_MONGO_URI=mongodb://127.0.0.1:27017`），`MongoIntegrationTest` 会在真实
MongoDB 上运行，使用自己新建的库并在结束后删除；它还覆盖组键索引的创建、部分成功的插入、换位和应用自建唯一索引下的冲突。
