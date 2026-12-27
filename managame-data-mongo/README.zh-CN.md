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
  排序集合字段先按列表解码，回填时由实体指定的比较器去重。
- 嵌套的 `Map`、`List`、`Set` 接口分别按 `ConcurrentHashMap`、`CopyOnWriteArrayList`、`CopyOnWriteArraySet` 解码。
  `ConcurrentHashMap` 不接受 null 值，读取到这样的条目会报错。
  解码写时复制列表和集合时先收集元素，再一次性加入，避免每个元素触发一次复制。
- 文档的 `_id` 缺失、为 null、数值 0 或空白字符串时，加载失败。`@GroupKey` 和 `@MapKey` 可以为 0，
  缺失或为 null 时解码失败。升级前请补齐旧文档的键。普通字段缺失时保留构造器给的值。
  Map 或集合字段本身为 BSON null 时也保留初始化的并发集合。
  集合内部的元素仍按各自的类型解码。

## 自动建索引

构建 GameData 时，Mapper 只在 `@GroupKey` 字段上按注解指定的顺序建普通索引，用于按组加载。
如果已有索引以全部组键字段开头，Mapper 会直接复用。部分索引和稀疏索引无法覆盖所有组，不计入判断。
建索引时 `cn.managame.data.mongo` 记录 INFO。设置 `createMissing(false)` 后，缺少可用索引时只记录 WARNING。

`@MapKey` 作为每组内存 Map 的键，用于组内查找。Mapper 保存字段值，不为它建索引或检查唯一性。
旧版本创建的复合唯一索引仍然生效。如需取消该约束，请在迁移时先建普通组键索引，再删除旧唯一索引。

```java
MongoEntityMapper mapper = MongoEntityMapper.builder(database).createMissing(false).build();
```

## 读取

`load` 按 `_id` 查文档，`loadGroup` 按分组字段查。整表常驻的 Repository 用 `loadTable` 读出全部文档。

## 写入

无事务的批量写入可能在部分文档已保存后中断。每个操作都按 id 幂等写入，数据错误可以拆成单条重放，
幂等批次遇到临时故障可以立即重试。整文档替换只写映射的字段，旧版本服务回写时可能移除新版本增加的字段。

| 操作 | 写法 |
| --- | --- |
| INSERT、DELETE_INSERT | 替换这个 `_id` 的文档，不存在就创建 |
| UPDATE | 替换这个 `_id` 的文档；匹配到的文档数少于这批的条数时失败 |
| DELETE | 按这批的 id `deleteMany` |

使用默认的组键索引时，同组物品互换槽位无需事务，单机部署也支持。此时只保证单个文档写入的原子性。
同组替换也遵守 `batchSize`，明确拒绝的批次会逐条写入。
副本集或分片集群上可以为替换批次启用事务。传入创建该 database 的同一个客户端，在 GameData 关闭后再关闭客户端。

```java
MongoEntityMapper mapper = MongoEntityMapper.builder(database).transactions(client).build();
```

启用后，只有 `DELETE_INSERT` 批次中至少两条记录属于同一组时，才在编码后用一个事务删除旧文档并插入新文档。
事务只覆盖当前批次。应用如果在组键和槽位上建了唯一索引，换位跨批次或拆成单行重试时可能发生唯一键冲突。
每组仅替换一条记录的批次、普通插入、更新和删除都使用批量操作。换位时 Mapper 不会单独提交删除操作。

写确认错误、驱动标记的可重试写入或临时事务错误会触发一次整批重试。
遇到 `UnknownTransactionCommitResult` 时，只在原会话中重试一次提交。
仍然失败时上报 `UnknownWriteResultException`，跳过事务重放。

应用负责分配唯一 id。插入已有 `_id` 的文档会替换原文档。UPDATE 批次中有文档缺失时会逐条写入，
缺失的文档交给 `DataErrorHandler`，单条更新失败也会立即上报。

## 构建与测试

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

先安装 managame-common 和 managame-data。测试在不需要服务器的情况下覆盖各种字段的编码和解码、保留初始化时的集合类、存成另一种类型的值按驱动的方式读出、应用为驱动已有 codec 的类注册的
codec 会被用到，以及拒绝
没有 `@Collection` 的类。提供地址时（`MANAGAME_DATA_MONGO_URI=mongodb://127.0.0.1:27017`），`MongoIntegrationTest` 会在真实
MongoDB 上运行，使用自己新建的库并在结束后删除；它还覆盖组键索引的创建、无事务换位，以及应用自建唯一索引下的事务换位。
