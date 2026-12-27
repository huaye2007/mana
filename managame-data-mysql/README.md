English | [中文](README.zh-CN.md)

# managame-data-mysql

Keeps [managame-data](../managame-data/README.md)'s entities and logs in MySQL: `MysqlEntityMapper` for
SingleRepository and GroupRepository, `MysqlLogWriter` for LogRepository. Depends on managame-data and the JDK's JDBC;
the application brings the driver and the connection pool.

```java
DataSource dataSource = ...;   // through a pool, with the URL options under "Driver settings"
GameData data = GameData.builder()
        .repositories(new MysqlEntityMapper(dataSource, json), List.of(Players.class, Items.class))
        .logRepositories(new MysqlLogWriter(logDataSource, json, ZoneId.of("Asia/Shanghai")), List.of(ItemLogs.class))
        .errorHandler(failures::save)
        .build();
```

## Tables

```java
@Table(name = "player")
public class Player {
    @Id private long id;
    private String name;
    @Column(name = "lv") private int level;                         // a column named otherwise
    private Map<Integer, Long> items = new ConcurrentHashMap<>();   // a JSON column
    Player() {}
}
```

- An entity or log needs `@Table(name)`. Each saved field is a column named after the field in snake case
  (`configId` is `config_id`), or by `@Column(name)`. The annotations are in `cn.managame.data.mysql.annotation`; the
  mappers, `JsonCodec` and `ColumnCodec` in `cn.managame.data.mysql`.
- The primitives, their boxes, String, char and byte[] are columns of their own. Anything else (collections, maps,
  objects, enums) is a JSON column through the `JsonCodec` given to the mapper or writer, which the application
  provides, for example over Jackson. The codec receives the decoding type from `EntityField.valueType()`.
  For `Scores extends ConcurrentHashMap<String, Integer>`, the codec reads a `ConcurrentHashMap<String, Integer>`
  and `EntityField.set` fills the initialized `Scores` instance.
  Sorted sets and `newKeySet()` fields decode through a list. A sorted map decodes through a
  `ConcurrentHashMap` before the entity's comparator orders its keys. Keep keys distinct under `equals`.
  The default JSON mapping requires concrete element types, including nested values. For dynamic fields
  such as `Map<String, Object>`, supply a `ColumnCodec` that restores concurrent collections at every level.
- Initialize each map and collection field on entities and table logs with a concurrent implementation.
  A null, ordinary or read-only collection, or a synchronized wrapper, fails the build. Custom codecs must
  return concurrent collections as well. A plain collection returned by a custom `JsonCodec` or `ColumnCodec`
  fails the load before the row enters the cache. For large lists a codec can decode into a temporary list and
  construct a `CopyOnWriteArrayList` once. `ConcurrentHashMap` cannot hold null values. Check existing JSON before
  upgrading. For a field-specific codec see [Fields kept your way](#fields-kept-your-way).
- When encoding a `CopyOnWriteArrayList`, iterate over it. A concurrent `clear()` can invalidate every
  index after a serializer reads `size()`. The [Jackson example](src/test/java/cn/managame/data/mysql/Fixtures.java)
  registers an iterator-based serializer on the application's `ObjectMapper`, including for nested lists.
- A column that is NULL leaves its field as the entity's constructor made it, so a field added to a class reads, in the
  rows stored before, as a new entity has it.
- A class without `@Table` fails the build with `IllegalArgumentException`, and a JSON field without a codec with
  `IllegalStateException`.

## Tables created for you

While GameData is built, `MysqlEntityMapper` creates what an entity's table lacks, so a new entity class, or a field
added to one, needs no SQL written by hand:

- **The table**, when there is none, with the `@Id` column as its primary key.
- **Columns for new fields** other than `@Id` are added together by one `ALTER TABLE ... ADD COLUMN (...)`.
  The application assigns historical rows to the correct group and slot when adding keys.
- **Explicit text types** on ordinary, unindexed String fields can widen existing columns. For example, changing
  `@Column(type = "VARCHAR(64)")` to `@Column(type = "VARCHAR(1024)")` or `@Column(type = "TEXT")` widens a
  `VARCHAR(64)` column on the next startup.
- **A non-unique index for group loads** on the `@GroupKey` columns alone, in annotation order. An existing index
  that starts with all group columns already supports these lookups. Only on-demand groups need this index.
  With `@Preload`, the mapper skips the group index check and creation. It still verifies the id and keeps existing indexes.

An existing table needs a `NOT NULL` id and a primary or unique key on the full `@Id` column alone. A compound key or a unique
index on a string prefix is insufficient. Missing ids, missing uniqueness or unreadable index metadata fail the build with
`DATA_LOAD_FAILED`, including with `createMissing(false)`. Populate unique ids and add the constraint before starting.

Before upgrading, make `@GroupKey` and `@MapKey` columns `NOT NULL` as well. Every Java primitive field
in an entity or a log base table requires a non-null SQL `DEFAULT`, including primitive ids and keys.
New columns use the constructor value unless `@Column(defaultValue = ...)` specifies another value.
The check accepts an existing non-null default even if it differs. Missing defaults fail startup, including
with `createMissing(false)`. The mapper keeps existing defaults.

`DEFAULT 0` on a numeric id is a schema placeholder. Supply a valid id on every insert, including direct SQL.
Fix zero or blank ids before loading existing rows. Only preloaded tables are scanned at startup.

The mapper checks the SQL types of `@Id`, `@GroupKey` and `@MapKey` at startup, even with `createMissing(false)`.
Integer keys require signed columns covering the Java type's range, for example `BIGINT` for `long` and
`INT` or `BIGINT` for `int`. String keys require variable-length text columns. Numeric conversion
can merge distinct values such as `'1'` and `'01'`. Incompatible keys fail the build with `DATA_LOAD_FAILED`.
Migrate incompatible key columns before upgrading. The mapper leaves keys unchanged.

For String `@Id` and `@GroupKey` fields, the mapper creates variable-length columns with MySQL's
`utf8mb4_0900_bin` collation. This preserves differences in case, accents and trailing spaces. The server must
support this collation. Check existing String keys before upgrading. An incompatible column fails the build and
must be migrated by the application. Ordinary text columns keep their usual collation.

`@MapKey` identifies an entry in the group's in-memory map. The mapper stores the field without creating an index
or enforcing uniqueness for it. A compound unique index created by an earlier version remains in effect. To retire
that constraint, create a plain group index and remove the old unique index during a schema migration.

The mapper logs schema changes at INFO. It never drops columns. New columns use the following types.

| Field | Column |
| --- | --- |
| long, int, short, byte | `BIGINT`, `INT`, `SMALLINT`, `TINYINT` |
| boolean, double, float, char | `TINYINT(1)`, `DOUBLE`, `FLOAT`, `CHAR(1)` |
| String | `VARCHAR(255)` |
| byte[] | `MEDIUMBLOB` |
| saved as JSON | `MEDIUMTEXT`: no length to think of, and written faster than MySQL's `JSON` type, see [Driver settings](#driver-settings) |
| with a `ColumnCodec` | the codec's `columnType()` |

- **Keys and primitives are `NOT NULL`**; any other column may be NULL.
- **A primitive's column defaults to the value the no-argument constructor gives the field**, so `int level = 1` added
  to a class is 1 in the rows stored before.
- **`@Column` says otherwise for one field**, each attribute optional:

```java
@Column(type = "VARCHAR(64)") private String name;                        // the column's type
@Column(type = "JSON") private Map<Integer, Long> items = ...;            // MySQL's JSON type, for a field the database queries into
@Column(defaultValue = "'none'") private String title;                    // the column's DEFAULT, as written in SQL
@Column(name = "lv", type = "SMALLINT", defaultValue = "1") private int level;
```

The mapper compares an explicit `@Column(type = ...)` with the database definition. It accepts a larger
`VARCHAR(n)` or any forward step in `VARCHAR → TEXT → MEDIUMTEXT → LONGTEXT`. Equal or smaller declarations
leave the column unchanged, including after a rollback. Other types, implicit defaults such as `VARCHAR(255)`,
keys, indexed columns, generated columns and log tables are excluded. MySQL applies all widenings for a table
in one `ALTER TABLE`, keeping existing values, nullability, defaults, character sets, collations and comments.

Changing a column from `VARCHAR` to `TEXT` rebuilds the table and blocks writes. Schedule large migrations
before deployment and avoid concurrent schema changes by different versions of the application.

Set `createMissing(false)` to manage the schema yourself. This disables creation and widening. A missing table or
column fails the build with `DataException` (`DATA_LOAD_FAILED`). A missing index for an on-demand group produces
a warning. With schema changes enabled, insufficient privileges to create or widen a column also fail the build.
In either mode, the mapper warns once if the JDBC URL lacks `rewriteBatchedStatements=true`.

```java
MysqlEntityMapper mapper = MysqlEntityMapper.builder(dataSource).json(json).createMissing(false).build();
```

Log tables are not created: the application makes the table of a log class, and `MysqlLogWriter` checks at build that
its columns can be read, as before.

## Fields kept your way

A field the rules would keep as JSON, or as a column of another type than the application wants, gets a `ColumnCodec`:
the column's type, the value JDBC binds for the field, and the field's value from the column.

```java
/** An enum kept as its name. */
record EnumAsName(Class<? extends Enum<?>> type) implements ColumnCodec {
    public String columnType() { return "VARCHAR(32)"; }
    public Object encode(Object value) { return ((Enum<?>) value).name(); }
    public Object decode(ResultSet resultSet, int index) throws SQLException {
        String name = resultSet.getString(index);
        return name == null ? null : Enum.valueOf((Class) type, name);
    }
}

MysqlEntityMapper mapper = MysqlEntityMapper.builder(dataSource)
        .json(json)                                              // still keeps what has no codec and is no scalar
        .columnCodecs(field -> field.type().isEnum() ? new EnumAsName((Class<? extends Enum<?>>) field.type()) : null)
        .build();
```

- **One function for every field**, asked once for each field of each entity type while GameData is built. It gets
  the `EntityField`: the field's name, its type, and the Java field for an annotation of the application's own, so it
  picks by any of them. Null leaves the field to the rules.
- **Key fields** (`@Id`, `@GroupKey`, `@MapKey`) keep their original values without a custom codec.
- **`decode` returning null**, for a column that is NULL, leaves the field as the constructor made it.
- A codec is called from write and load threads at once. `MysqlLogWriter` keeps logs by the rules only.

## Reading entities

The mapper prepares SQL once per table. `load` and `loadGroup` each use one SELECT. For a repository marked with
`@Preload`, `loadTable` reads the whole table at startup with one SELECT. For deletes, id checks and joined
updates, the mapper builds SQL for 1 through 100 rows at startup. A batch of 133 rows uses the 100-row and
33-row statements in one transaction. Only actual rows have parameters.

## Writing entities

- **Each batch runs in one transaction.** A rejected statement rolls back before the writer tries smaller batches.
  Each retry preserves the original operation, including INSERT. If the commit result is unknown, the writer
  reports each entry with `UnknownWriteResultException` without replaying the batch. This includes an unchecked
  exception from a connection wrapper during `commit()`. After an acknowledged commit, failures restoring
  auto-commit or closing the connection only generate a warning. In a replacement batch all deletes
  precede all inserts in one transaction. Replacements also respect `batchSize`. An application-defined
  unique index on group and slot can reject a swap split across batches or retried one row at a time.
- **INSERT** uses a JDBC batch. With `rewriteBatchedStatements=true`, the driver can combine the rows.
- **UPDATE** changes only mutable columns on existing rows. Use `insert` for new rows. A missing id rolls
  back the batch. The writer retries each row separately and reports failures to `DataErrorHandler`.
  MySQL 8.0.19 or later uses a [VALUES ROW](https://dev.mysql.com/doc/refman/8.0/en/values.html) join for
  batches of 2 to 100 rows with `int` and `long` ids. Single rows use `UPDATE ... WHERE id = ?`.
  Other id types or servers use the same single-row SQL in a JDBC batch.
  When the driver reports zero or an uncertain count, the mapper checks the ids in the same transaction.
  A single id uses one parameter, including when a failed batch is retried one row at a time.
  Unchanged rows succeed. For key-only types, the mapper validates each id and checks that it exists
  without encoding a row. Replace saved `byte[]` values as a whole because a pending batch can retain the original array.
- **DELETE** uses one id or a batch of `IN` statements of up to 100 ids each.
- The mapper normally reads index metadata once per table at startup. Rebuild it after changing the indexes.
- **What is tried again.** JDBC exception types identify connection failures, timeouts and rollbacks.
  Retry once before commit for these failures. At commit only `SQLTransactionRollbackException` permits a retry.
  A plain `SQLException` (including some read-only errors) does not signal a transient failure. If it occurs at
  commit, report an unknown result without replay. Schema checks use metadata. A rejected batch is split into individual writes.
  Final failures go to `DataErrorHandler` in the same round.
  `MysqlLogWriter` uses the same rules, including the protection against duplicate logs after a lost commit reply.
- Keep the pool larger than GameData's `writeThreads` plus the loads that run at once.

## Driver settings

Earlier measurements with the former upsert path used MySQL 9.7 on the same machine, 1,000 rows changed a round, with managame-benchmark's `mysqlserver`
benchmarks:

| URL option | Why |
| --- | --- |
| `rewriteBatchedStatements=true` | the driver can combine batches of INSERTs into multi-row statements |
| `cachePrepStmts=true&prepStmtCacheSqlLimit=1000000` | the driver keeps its parse of each statement, which for a wide table is longer than the default limit of 256 characters: the writing thread's CPU fell by two thirds and its allocation by 40% |
| `prepStmtCacheSize=250` | room for every table's statements |
| `useServerPrepStmts=true` | the server keeps the statements too: as many rows a second with less client work, such as 3.0 instead of 7.0 µs and 4.9 instead of 7.7 KB a row for bags of JSON |
| `useLocalSessionState=true` | settings the connection already has are not sent again |

With all of them, a round wrote 40,000 changed players (ten columns) a second, 50,000 items or inserts and deletes,
and 21,000 bags of a 50-entry JSON column.

- **Columns for JSON fields.** Prefer `TEXT` (or `MEDIUMTEXT`) to MySQL's `JSON` type unless the database queries
  inside them: MySQL parses and converts every value written to a `JSON` column. Updating a 50-entry document ran at
  about 21,000 rows a second in `JSON` and 30,000 to 38,000 in `TEXT`.
- **Reads** are a round trip each: a cold `get` cost about 40 µs of client CPU and 14 KB, about what the driver alone
  spends on one SELECT.
- **TLS.** The driver uses TLS when the server offers it (`sslMode=PREFERRED`), which cost about 8 µs a query; on a
  network that needs no encryption, `sslMode=DISABLED` saves it.

## Writing logs

```java
@Table(name = "item_log")
public class ItemLog {
    private long playerId;
    private int configId, delta;
    @PartitionKey(type = PartitionType.DAY) private long createdAt;   // epoch milliseconds: item_log_20261031
    ItemLog() {}
}
```

- A log class follows the entity rules (fields not final, a no-argument constructor), without keys.
- `@PartitionKey` splits the table: VALUE uses an integral or String field as the suffix, DAY, MONTH and YEAR format
  epoch milliseconds in the writer's partition zone (UTC by default). Within a batch, the writer reuses the
  current partition while timestamps stay in its local calendar interval. Logs may arrive out of order.
  For `VALUE`, the writer groups rows by the field value and builds each table name once per batch.
  It checks every suffix (ASCII letters, digits and underscores) and full name (up to 64 characters) before
  preparing any new partition. On first use, the writer checks the exact table name in JDBC metadata and
  creates a missing table with `CREATE TABLE IF NOT EXISTS ... LIKE` outside the transaction.
  Later batches reuse the prepared SQL.
  Keep active partition tables in place while the writer is running.
- A batch is one transaction, whatever partition tables its logs go to.
- Without `@PartitionKey`, the writer prepares the INSERT SQL at startup and sends each batch straight to the base table.

## Logging

`cn.managame.data.mysql` uses `System.Logger`. INFO records table, column and group index creation, text column
widening and new log partitions. WARNING reports a missing `rewriteBatchedStatements=true` in the JDBC URL
or a missing index for an on-demand group when creation is disabled. The `cn.managame.data` logger records
write rounds and failures.

## Build and test

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

Install managame-common and managame-data first. The tests run against H2 in MySQL mode, a real database in memory,
through GameData, covering rows with JSON columns, loading JSON into the initialized collection, a preloaded table,
batch deletes and updates, group loads, slot swaps across batches with a plain group index, rollback on a unique constraint
violation, a bad row dropped and the others written,
immediate retries after connection failures, final failure reporting, no replay after an uncertain commit,
missing rows rejected on update, mappings refused at build, a table created for an entity
that has none, the columns of fields added since with the constructor's values in the rows stored before, a grouped
type's non-unique index created and an index the table has on its group left as it is, nothing created by a mapper told to
leave the tables alone, a field kept by a codec of the application's, a column created as its annotation says, and
logs in day partitions cut in the partition zone, in one batch. `MysqlIntegrationTest` runs against a real MySQL when given a database that can be
thrown away:

```bash
MANAGAME_DATA_MYSQL_URL=jdbc:mysql://127.0.0.1:3306/scratch?rewriteBatchedStatements=true
MANAGAME_DATA_MYSQL_USER=... MANAGAME_DATA_MYSQL_PASSWORD=...
```
