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
- Collections and maps (with String, Integer or Long keys) are arrays and documents of their elements, created again
  as the class the field is initialized with. byte and short are stored as int32. Reading a fractional or out-of-range
  value into either field fails. Float and char use double and string.
  Anything else is as the database's codec registry has it, where the application registers its own classes. A long,
  int, boolean, double, String or byte[] that the driver's own codec would write is made into its BSON value at once,
  without the writer and document a codec needs around it; a codec the application registered for such a class is
  asked as any other. Timed in a loop on one thread without a server, an entity of ten such fields and a map of twenty
  longs is encoded in about 0.7 µs and 3.4 KB, where through the codecs it took 2.5 µs and 18 KB, and decoded in about
  0.9 µs and 1.5 KB, where it took 2.7 µs and 17.6 KB.
- A field missing from a document keeps the value the constructor gives it, so fields can be added without migrating.

## The index created for you

MongoDB makes collections and fields by itself; what it does not make is the index every load of a group searches by.
While GameData is built, the mapper creates, for a grouped type, a unique index on its `@GroupKey` and `@MapKey` fields,
unless an index of the collection already starts with the group fields, and logs it at INFO (logger
`cn.managame.data.mongo`). An application that keeps its indexes itself builds the mapper with `createMissing(false)`:
nothing is created then, and a collection without an index on its group fields is warned of. An ordinary group
index without the full compound unique constraint also triggers a warning.

```java
MongoEntityMapper mapper = MongoEntityMapper.builder(database).createMissing(false).build();
```

## Reading

`load` finds a document by `_id`, `loadGroup` by the group fields and `loadAll` with `_id $in` queries of up to
500 ids each. `loadTable` reads every document of a preloaded collection.

## Writing

An ordered bulk may stop after committing some documents. Each write is idempotent by id, so a data error can
be isolated by replaying individual writes. An uncertain result leaves the batch for the next round.
Replacement writes include only mapped fields. An older writer can erase fields introduced by a newer version.

| Operation | Written as |
| --- | --- |
| INSERT, DELETE_INSERT | replace the document with this `_id`, creating it when missing |
| UPDATE | replace the document with this `_id`; fails when fewer documents matched than the batch has |
| DELETE | `deleteMany` of the batch's ids |

When documents in the same group can trade slots under a unique index, enable transactions on a replica set
or sharded cluster. Use the client that supplied the database and keep it open until GameData closes.

```java
MongoEntityMapper mapper = MongoEntityMapper.builder(database).transactions(client).build();
```

When a `DELETE_INSERT` batch contains at least two rows from the same group, the mapper encodes the documents,
deletes their ids and inserts the replacements in one transaction. Batches with one replacement per group and
ordinary inserts, updates and deletes use bulk writes. A standalone server cannot support this swap. Without transactions a conflicting
swap fails at the unique index. The mapper never performs a separate committed delete for it.

The mapper keeps a batch for retry on write concern errors or driver labels for retryable writes, transient
transaction errors and unknown commit results.

An insert therefore also replaces a document another writer stored with the same `_id`; the application assigns ids
uniquely. A failed UPDATE batch is written again one document at a time: the others are written, and the missing
document goes to the DataErrorHandler. An update that fails alone in its batch waits for the next round, as managame-data
gives a row up only when others of its batch are written.

## Build and test

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

Install managame-common and managame-data first. The tests cover encoding and decoding every kind of field without a
server, initialized collections kept, a value stored as another type read as the driver reads it, a codec the
application registered for a class the driver has one for being asked, and a class without `@Collection` refused.
`MongoIntegrationTest` runs against a real MongoDB when given its address
(`MANAGAME_DATA_MONGO_URI=mongodb://127.0.0.1:27017`), in a database of its own that it drops; it also covers the unique
index of a grouped type created once, and none created by a mapper told not to.
