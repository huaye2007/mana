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
- 集合和 Map（key 为 String、Integer 或 Long）存为由元素组成的数组和文档，加载时创建成字段初始化时的那个类。byte 和 short 存为 int32，读取时遇到小数或超出范围的值会报错。
  float 和 char 分别存为 double 和 string。其他类型按数据库的 codec registry 处理，应用在那里注册自己的类。
  long、int、boolean、double、String、byte[] 如果用的是驱动自带的 codec，就直接转成对应的 BSON 值，不需要 codec 外面那层
  writer 和文档；应用为这些类注册了自己的 codec 时，照样走它的 codec。单线程循环计时、不连服务器：十个这类字段加一个
  二十项 long 的 map 的实体，编码约 0.7 微秒、3.4 KB（经过 codec 时是 2.5 微秒、18 KB），解码约 0.9 微秒、1.5 KB（原来是
  2.7 微秒、17.6 KB）。
- 文档里缺少的字段保留构造器给的值，所以加字段不需要迁移数据。

## 自动建索引

集合和字段 MongoDB 自己会建；它不会建的，是每次加载一个组都要用到的索引。构建 GameData 时，Mapper 会为分组类型在
`@GroupKey` 和 `@MapKey` 字段上建一个唯一索引（集合上已经有以组键字段开头的索引时不建），并记一条 INFO（logger 是
`cn.managame.data.mongo`）。自己管理索引的应用，用 `createMissing(false)` 构建 Mapper：这时什么都不建，集合在组键字段上
没有索引时记一条 WARNING。已有普通组键索引但缺少完整复合唯一约束时也会告警。

```java
MongoEntityMapper mapper = MongoEntityMapper.builder(database).createMissing(false).build();
```

## 读取

`load` 按 `_id` 查文档，`loadGroup` 按分组字段查，`loadAll`（`getAll` 用它）按每批最多 500 个 id 用 `_id $in` 查询，`loadTable`（整表常驻的
Repository 用它）读出全部文档。

## 写入

无事务的批量写入可能在部分文档已保存后中断。每个操作都按 id 幂等写入，数据错误可以拆成单条重放，
幂等批次遇到临时故障可以立即重试。整文档替换只写映射的字段，旧版本服务回写时可能移除新版本增加的字段。

| 操作 | 写法 |
| --- | --- |
| INSERT、DELETE_INSERT | 替换这个 `_id` 的文档，不存在就创建 |
| UPDATE | 替换这个 `_id` 的文档；匹配到的文档数少于这批的条数时失败 |
| DELETE | 按这批的 id `deleteMany` |

如果同组物品需要在唯一索引下互换槽位，请使用副本集或分片集群并启用事务。传入创建该 database 的同一个客户端，
在 GameData 关闭后再关闭客户端。

```java
MongoEntityMapper mapper = MongoEntityMapper.builder(database).transactions(client).build();
```

启用后，只有 `DELETE_INSERT` 批次中至少两条记录属于同一组时，才在编码后用一个事务删除旧文档并插入新文档。
每组仅替换一条记录的批次、普通插入、更新和删除都使用批量操作。单机部署不支持这种换位。未启用事务时，换位遇到唯一键冲突会失败，
Mapper 不会单独提交删除操作。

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
MongoDB 上运行，使用自己新建的库并在结束后删除；它还覆盖分组类型的唯一索引只建一次，以及被告知不建的 Mapper 不建索引。
