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
  Sorted sets and `newKeySet()` decode through a list. Sorted maps decode through a concurrent hash map
  before applying the constructor's comparator. Loading fails if the comparator merges decoded keys.
  The mapper requires concrete collection element types at every level. Replace raw declarations and
  `Object` elements with explicit types such as `Map<String, List<Long>>` before startup.
- Nested `Map`, `List` and `Set` interfaces decode into `ConcurrentHashMap`, `CopyOnWriteArrayList` and
  `CopyOnWriteArraySet` respectively. A null map value cannot be loaded into `ConcurrentHashMap`.
  The decoder adds elements to copy-on-write lists and sets in one batch.
- A missing, null, numeric zero or blank `_id` fails the load. Store every `@GroupKey` and `@MapKey` explicitly.
  These keys may be zero. A missing or null key fails decoding. Ordinary missing fields keep their constructor values.
  A BSON null for a map or collection field
  also leaves the initialized collection in place. Elements still decode according to their own types.

## The index created for you

For on-demand group loads, the mapper creates a non-unique index on the `@GroupKey` fields in annotation order.
With `@Preload`, it skips listing and creating group indexes. Existing indexes remain in place.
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

`load` finds a document by `_id` and `loadGroup` by the group fields. `loadTable` reads the whole collection at startup
for a repository marked with `@Preload`. Both multi-document reads close their cursor even if decoding fails.

## Writing

The database must acknowledge writes. Both the mapper constructor and the builder's `build()` reject
`WriteConcern.UNACKNOWLEDGED` (`w=0`) with `IllegalArgumentException` before accessing any collection.

An ordered bulk may stop after committing some documents. Each write is idempotent by id, so a data error can
be isolated by replaying individual writes. An idempotent batch can be retried immediately.
Updates encode the entire document. For large inventories with few changes per round, consider using
a `GroupRepository` with one document per item. A cold read still loads the whole group.
Replacement writes include only mapped fields. An older writer can erase fields introduced by a newer version.

| Operation | Written as |
| --- | --- |
| INSERT | insert documents in bulk. On an individual duplicate, accept an identical document as a replay and reject a different one |
| DELETE_INSERT | replace the document with this `_id`, creating it when missing |
| UPDATE | replace the document with this `_id`; fails when fewer documents matched than the batch has |
| DELETE | `deleteOne` by `_id` for one document, `deleteMany` with `$in` for several |

The application assigns unique ids. An ordered INSERT can stop after writing a prefix of the batch.
When the server confirms that prefix, the writer counts those documents once and retries only the
remaining rows individually. A write concern error never confirms a prefix. Transient failures allow
one immediate batch retry. Retries reuse the BSON encoded for the original attempt. Updates recorded
during the insert are written in the next round.

On a single duplicate key error the mapper reads the document by `_id` and compares it with the original BSON.
If that read fails transiently and the retry is still available, only the read is retried.
An identical document counts as success. A different document or a failed check blocks further writes to
the id until GameData is rebuilt. If another unique index rejected the insert and the id is free, the
insert still fails but the id remains usable. The writer reuses this check.

The default BSON codec retains the `byte[]` reference. Replace the entire array in an update, for example
`players.update(id, p -> p.avatar = bytes.clone())` when the caller will reuse `bytes`. Modifying the old
array in place can change an insert being retried and cause a duplicate id conflict.

The mapper writes each replacement atomically by id. Remove `.transactions(client)` from older builder
calls. It no longer starts a multi-document transaction. With the default group index, items can swap
slots on a standalone server. A unique index on group and slot can reject swaps even within one batch.
Replacements respect `batchSize`. When an UPDATE matches too few documents, the writer retries each row
and reports missing documents to `DataErrorHandler`.

## Build and test

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

Install managame-common and managame-data first. The tests cover encoding and decoding every kind of field without a
server, initialized collections kept, a value stored as another type read as the driver reads it, a codec the
application registered for a class the driver has one for being asked, and a class without `@Collection` refused.
`MongoIntegrationTest` runs against a real MongoDB when given its address
(`MANAGAME_DATA_MONGO_URI=mongodb://127.0.0.1:27017`), in a database of its own that it drops; it covers group
index creation, partially successful inserts, swaps and conflicts with an application-defined unique index.
