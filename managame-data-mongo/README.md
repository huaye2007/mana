English | [中文](README.zh-CN.md)

# managame-data-mongo

Keeps [managame-data](../managame-data/README.md)'s entities in MongoDB: `MongoEntityMapper` for SingleRepository
and GroupRepository. Depends on managame-data and the MongoDB sync driver. Logs are the application's to write, with
any `LogWriter`.

```java
MongoDatabase database = MongoClients.create("mongodb://127.0.0.1:27017").getDatabase("game");
GameData data = GameData.builder()
        .repositories(new MongoEntityMapper(database), List.of(Players.class, Mails.class))
        .errorHandler(failures::save)
        .build();
```

## Collections

```java
@Collection(name = "player")
public class Player {
    @Id private long id;                                            // saved as _id
    @Field(name = "nick") private String name;                     // a field named otherwise
    private Map<Integer, Long> items = new ConcurrentHashMap<>();   // a document
    Player() {}
}
```

- An entity needs `@Collection(name)`; `prepare` refuses a class without it with `IllegalArgumentException`. Its `@Id`
  is `_id`, and every other saved field is named after the field in snake case, or by `@Field(name)`. The annotations
  are in `cn.managame.data.mongo.annotation`; the mapper in `cn.managame.data.mongo`.
- Collections and maps (with String, Integer or Long keys) are arrays and documents of their elements.
  byte and short are stored as int32. Reading a fractional or out-of-range
  value into either field fails. Float and char use double and string.
  Anything else is as the database's codec registry has it, where the application registers its own classes. A long,
  int, boolean, double, String or byte[] that the driver's own codec would write is made into its BSON value at once,
  without the writer and document a codec needs around it; a codec the application registered for such a class is
  asked as any other. Timed in a loop on one thread without a server, an entity of ten such fields and a map of twenty
  longs is encoded in about 0.7 µs and 3.4 KB, where through the codecs it took 2.5 µs and 18 KB, and decoded in about
  0.9 µs and 1.5 KB, where it took 2.7 µs and 17.6 KB.
- If two document keys such as `"01"` and `"1"` convert to the same Integer or Long, loading fails.
  String keys keep both entries.
- Initialize each map and collection field with a concurrent implementation. A null, ordinary or read-only
  collection, or a synchronized wrapper, fails the build. The mapper restores the initial collection,
  including `ConcurrentHashMap.newKeySet()` and subclasses with fixed element types such as
  `Scores extends ConcurrentHashMap<String, Integer>`.
  A sorted set field is buffered as a list until the entity's comparator can decide which values are distinct.
- Nested `Map`, `List` and `Set` interfaces decode into `ConcurrentHashMap`, `CopyOnWriteArrayList` and
  `CopyOnWriteArraySet` respectively. A null map value cannot be loaded into `ConcurrentHashMap`.
  The decoder adds elements to copy-on-write lists and sets in one batch.
- A missing, null, numeric zero or blank `_id` fails the load. Store every `@GroupKey` and `@MapKey` explicitly.
  These keys may be zero. A missing or null key fails decoding. Ordinary missing fields keep their constructor values.
  A BSON null for a map or collection field
  also leaves the initialized collection in place. Elements still decode according to their own types.

## The index created for you

While GameData is built, the mapper creates a non-unique index on the `@GroupKey` fields alone, in annotation order.
An existing index starting with all group fields can serve the same lookup. Partial and sparse indexes do not
cover every group. The mapper logs index creation at INFO under `cn.managame.data.mongo`. With
`createMissing(false)` it only warns if no suitable index exists.

`@MapKey` identifies an entry in the group's in-memory map. The mapper stores the field without creating an index
or enforcing uniqueness for it. A compound unique index created by an earlier version remains in effect. To retire
that constraint, create a plain group index and remove the old unique index during a schema migration.

```java
MongoEntityMapper mapper = MongoEntityMapper.builder(database).createMissing(false).build();
```

## Reading

`load` finds a document by `_id` and `loadGroup` by the group fields. `loadTable` reads every document of a
preloaded collection.

## Writing

An ordered bulk may stop after committing some documents. Each write is idempotent by id, so a data error can
be isolated by replaying individual writes. An idempotent batch can be retried immediately.
Replacement writes include only mapped fields. An older writer can erase fields introduced by a newer version.

| Operation | Written as |
| --- | --- |
| INSERT, DELETE_INSERT | replace the document with this `_id`, creating it when missing |
| UPDATE | replace the document with this `_id`; fails when fewer documents matched than the batch has |
| DELETE | `deleteMany` of the batch's ids |

With the default group index, items can swap slots without transactions, including on a standalone server.
Replacements respect `batchSize` and are retried individually on a definite rejection. These writes are
atomic per document. On a replica set or sharded cluster, you can enable transactions for replacement
batches. Use the client that supplied the database and keep it open until GameData closes.

```java
MongoEntityMapper mapper = MongoEntityMapper.builder(database).transactions(client).build();
```

With this option, a `DELETE_INSERT` batch containing at least two rows from the same group runs in one
transaction. The mapper encodes the documents first, then deletes their ids and inserts the replacements.
Transactions never span batches. A unique index on group and slot can reject a swap split across batches
or retried one row at a time.
Batches with one replacement per group and ordinary inserts, updates and deletes use bulk writes.

Write concern errors, retryable writes and transient transaction errors allow one immediate batch retry.
For `UnknownTransactionCommitResult`, the mapper retries only the commit once on the same session. If that
fails, it reports `UnknownWriteResultException` without replaying the transaction.

The application assigns unique ids. Inserting with an existing `_id` replaces that document.
An UPDATE batch with missing documents is retried one document at a time. Each missing document goes to
`DataErrorHandler`, even if it was the only document in the batch.

## Build and test

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

Install managame-common and managame-data first. The tests cover encoding and decoding every kind of field without a
server, initialized collections kept, a value stored as another type read as the driver reads it, a codec the
application registered for a class the driver has one for being asked, and a class without `@Collection` refused.
`MongoIntegrationTest` runs against a real MongoDB when given its address
(`MANAGAME_DATA_MONGO_URI=mongodb://127.0.0.1:27017`), in a database of its own that it drops; it covers group
index creation, swaps without transactions and transactions under an application-defined unique index.
