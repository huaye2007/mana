English | [中文](README.zh-CN.md)

# managame-data

A game server's data in memory, written behind it. Business code reads and changes entities in memory only; every
second a round writes what changed, in batches, wherever the application chose. Game data comes in two shapes, and
there is a repository for each, plus one for logs:

| Repository | In memory | Loaded by | For example |
| --- | --- | --- | --- |
| `SingleRepository<ID, E>` | `Map<ID, E>` by `@Id` | the id | players, guilds |
| `GroupRepository<MK, E>` | `Map<GroupKeys, Map<MK, E>>`: groups by their `@GroupKey` values, each a map by `@MapKey` | every `@GroupKey` field equal | a player's items, quests, mails |
| `LogRepository<E>` | nothing | never read back | item flows, logins |

Depends on managame-common and [Caffeine](https://github.com/ben-manes/caffeine), which keeps the repositories'
entities in memory. This project knows no database: an `EntityMapper` loads and writes entities, a `LogWriter` writes
logs, and the application picks them per repository:

| Project | Gives |
| --- | --- |
| [managame-data-mysql](../managame-data-mysql/README.md) | `MysqlEntityMapper` and `MysqlLogWriter` |
| [managame-data-mongo](../managame-data-mongo/README.md) | `MongoEntityMapper` |
| the application | any `LogWriter`, such as one that reports logs over HTTP, or its own `EntityMapper` |

| Package | Holds |
| --- | --- |
| `cn.managame.data` | what business code uses: `GameData`, the repositories, `GroupKeys`, `MapKeys`, `DataException`, `DataFailure`, `DataErrorHandler`, `DataOperation` |
| `cn.managame.data.annotation` | `@Repository`, `@Preload`, `@Id`, `@GroupKey`, `@MapKey` |
| `cn.managame.data.spi` | what a database or log destination implements: `EntityMapper`, `LogWriter`, and what they read, `EntityType`, `EntityField`, `Change`, with `RetryableFailures`, `InsertFailureException`, `UnknownWriteResultException` and `DelegatingEntityMapper`, for a mapper around another |
| `cn.managame.data.internal` | the implementation; public only so the other packages can reach it, not API, and it may change in any release |

## Quick start

An entity is a plain class: every field that is neither static nor transient is saved.

```java
public class Player {                // @Table(name = "player") for MySQL, @Collection(name = "player") for MongoDB
    @Id private long id;
    private String name;
    private int level;
    private Map<Integer, Long> items = new ConcurrentHashMap<>();
    private transient long lastSeen;                                // not saved
    Player() {}
    Player(long id) { this.id = id; }
    public void levelUp() { level++; }
}

public class Item {
    @Id private long uid;            // the entity's primary key
    @GroupKey private long playerId; // a group is loaded by it
    @MapKey private int slot;        // key in the group's in-memory map
    private int configId, count;
    Item() {}
    public void addOne() { count++; }
}

public record ItemLog(long playerId, int slot, int delta) {}    // a log can be any class
```

Declare each repository as an empty subclass. Applications can discover single, group and log repositories
through the runtime annotation `cn.managame.data.annotation.Repository`. Explicit registration can omit it.

```java
@Repository
public class Players extends SingleRepository<Long, Player> {}  // ID is Long for @Id long
@Repository
public class Items extends GroupRepository<Integer, Item> {}    // MK is Integer for @MapKey int
@Repository
public class ItemLogs extends LogRepository<ItemLog> {}
```

At startup, pass entity repository classes and their mapper to `repositories`, and log repository classes and
their writer to `logRepositories`. GameData creates the instances and does no classpath scanning.

```java
LogWriter logService = (logType, logs) -> http.post("/logs/" + logType.getSimpleName(), json.encode(logs));

GameData data = GameData.builder()
        .repositories(new MysqlEntityMapper(dataSource, json), List.of(Players.class, Items.class))
        .logRepositories(logService, List.of(ItemLogs.class))
        .errorHandler(failures::save)                     // required: keeps what could not be written
        .build();
Players players = data.repository(Players.class);

Player player = players.getOrCreate(id, Player::new);    // inserted when the database has none
players.update(id, p -> p.levelUp());                    // change and record in one call
Items items = data.repository(Items.class);
ItemLogs logs = data.repository(ItemLogs.class);
GroupKeys owner = GroupKeys.of(id);
for (int slot = 0; slot < 2; slot++) {
    if (items.update(owner, slot, Item::addOne)) {     // reuse owner, skip empty slots
        logs.insert(new ItemLog(id, slot, 1));
    }
}
...
data.close();                                            // writes what is left
```

## Entities

- **Fields.** Every instance field that is neither static nor transient is saved, superclass fields first; none may be
  final. How a field is named and stored is the mapper's, and so is making room for it: the MySQL and MongoDB mappers
  create what a table or collection lacks while GameData is built, unless told to leave that to the application.
- **A no-argument constructor**, which may be private. Initialize each saved `Map` or `Collection` field with
  a concurrent implementation, for example `Map<Integer, Long> items = new ConcurrentHashMap<>();`.
  Use `CopyOnWriteArrayList` for lists and `CopyOnWriteArraySet` or `ConcurrentSkipListSet` for sets.
  `ConcurrentHashMap.newKeySet()` also works. A map's `keySet()` view cannot accept new elements during loading.
  `build()` checks the actual values on a sample instance, including inherited fields and collections already
  present as elements or map values. A null field, ordinary collection or
  read-only collection fails the build with an `IllegalArgumentException` naming the field and a suggested type.
  `Collections.synchronized*` wrappers also fail because traversal requires an external lock.
  Sorted sets and `newKeySet()` decode through a list. Sorted maps decode through a concurrent hash map
  before the constructor's comparator orders the keys. The keys must remain distinct under `equals`.
  Loading fails if the comparator merges two decoded keys.
  Specify element types at every level. The default mappings reject raw collections and `Object` elements
  such as `Map<String, Object>` during preparation. Use a field-specific codec for dynamic values.
  After checking all entities and repositories, GameData prepares log writers before entity mappers, then
  preloads tables. A repeated id fails a group load or preload with `DATA_LOAD_FAILED`. Preloading also checks across groups.
  DDL executed by a mapper can remain in effect if a later mapper fails.
- **Keys.** `@Id`, `@GroupKey` and `@MapKey` fields are integral or String, assigned by the application (there are no
  auto-increment ids, since inserts are written later) and never changed. Several GroupKey or MapKey fields each need a
  distinct `order`: the group key is then `GroupKeys.of(a, b)` in that order, and the map key `MapKeys.of(a, b)`, the
  values joined by `':'`. Empty parts keep their position, so `MapKeys.of("", "axe")` returns `":axe"`.
  With several `@MapKey` fields, `MK` is `String`.
  Prefer constructor-assigned keys without setters. An update callback that changes a key is rejected.
  The repository restores the keys even if the callback throws. Other fields are not rolled back.
  The built-in mappers write the keys validated when the change was recorded. A callback cannot redirect
  or cancel an earlier insert by changing its id during a flush. Ordinary fields stay live.
  Give each entity a nonzero integer or a nonblank string as its `@Id`. An invalid id fails the operation,
  including when a mapper returns one during an on-demand read or preload. Group and map keys may be zero.
  When calling a mapper directly, pass the exact boxed type for each id and group key.
  If `loadGroup` returns a row from a different group, the repository fails the load before caching any rows.
  `GroupRepository` checks `@MapKey` uniqueness in memory. Inserting a duplicate in a group throws
  `IllegalStateException`. Loading a group with duplicate map keys fails with `DATA_LOAD_FAILED`. The annotation
  does not request a database index or unique constraint.
  `delete(entity)` checks the id at that group and map key in memory. Repeating a delete after another item
  takes the slot leaves the new item untouched.

## Reading and changing

- **Reads come from memory.** An entity or group not in memory is loaded on the asking thread, once however many
  threads ask for it at the same time: they all wait for that load and get the same instances. The asking threads block
  while the database answers: fine on a virtual thread, as managame-runtime's Routes are by default, never on a Netty
  EventLoop. A group is always loaded whole, by reads and changes alike. What reads return is live and for reading:
  change entities and groups through the repository.
- **Read multiple ids with `get(id)` for each one.** Concurrent reads of the same id share a successful load in that
  repository. Each distinct id missing from memory may require its own query. A failed load can be retried.
- **Update by key when you have the keys.** Reuse one `GroupKeys` for the group and call
  `update(groupKey, mapKey, change)` for each slot. An empty slot returns false and skips the callback.
  Both this form and `update(id, change)` record the change for you. If you change an entity directly, call
  `update(entity)` afterwards. A change is written with the state the entity has when its
  round writes it, read then by a write thread. The callback runs outside the cache lock. If a read reloads an
  expired entry before the change is recorded, both update forms keep the changed instance in the cache.
  Group inserts and deletes also apply to the reloaded group.
- **Replace saved byte arrays as a whole.** Once an entity holds a `byte[]`, a writer or a retry may still
  be reading it. Assign a new array even when only one byte changes. This also applies to arrays in collections.
  If the caller might reuse its buffer, copy it before assigning it.
- **Concurrent creation.** If another caller inserts the id while a `getOrCreate` factory runs, its row wins.
  When the cached miss has expired, an on-demand repository checks pending changes and, if needed, the database again.
- **Keep collections safe for concurrent traversal.** The writer can read an entity while business code
  changes it. A batch change such as `putAll` can be partially visible to that writer. `EntityField.set` rejects
  a non-concurrent collection returned by a codec when loading a field. It does not scan the decoded elements.
  Custom codecs must preserve concurrent nested values, as must the application when assigning or adding values.
- **Serialize changes to the same entity or slot.** The application orders all changes to a given entity and all
  changes to the same group key and map key, even when two ids use the slot in turn. Order `deleteGroup` with
  all changes to that group. A player's Route can do this for the player's entire bag. Reads may overlap changes.
- **Get entities by id in each task**, and keep none across tasks, in a session object for instance: an entity unused
  for `cacheExpire` leaves memory, a later `get` loads another instance, and changing the one kept then replaces it,
  losing what was changed on the other.
- **Memory knows which rows exist.** `insert` of an id in memory throws `IllegalStateException`; `update` of an id known
  not to exist throws; `delete` of one does nothing. `get` of an id the database does not have remembers that, so asking
  again does not ask the database. Changes of ids not in memory never read the database.
- **Leaving memory.** An entity or group expires after `cacheExpire` (30 minutes by default) without access. A
  later read loads it again, with its changes not yet written laid over what the database returns: the very same
  instances, so a reload never returns older data than memory had.
- **Whole tables.** Mark a concrete `SingleRepository` or `GroupRepository` with `@Preload` and register it
  alongside on-demand repositories. At startup, `build()` calls the mapper's `loadTable` once. Entries never expire.
  A missing id or group is absent. Reads stay in memory. `all()` returns a live view for reading only.
  The outer map reflects group additions and removals. Deleting the last row removes the group. Inserting into
  that group again creates a new inner map. Copy the outer keys if you need a snapshot of group membership.
  The build fails if the mapper lacks `loadTable` or a log repository carries `@Preload`.

For example, if all guilds fit in memory, pass `Guilds.class` and `Players.class` together to `repositories(mapper, types)`.
This loads every guild at startup and still loads players by id on demand.

```java
@Repository
@Preload
public class Guilds extends SingleRepository<Long, Guild> {}
```

## Skipping loads of new data

When a server opens, thousands of roles are created within minutes, and each asks dozens of repositories for its data:
reads of rows no table has yet. For on-demand reads, SingleRepository calls `EntityMapper.load` and
GroupRepository calls `EntityMapper.loadGroup`. Both pass the `EntityType`. To skip these queries for new roles,
wrap the database mapper in a `DelegatingEntityMapper` (in `cn.managame.data.spi`). It forwards every call by default,
so the application only needs to override `load` and `loadGroup`. For a new role, `get` returns null and remembers the
absence, a group starts empty, and inserts are written as usual.

```java
/** By the application's rule that a role's id is always a field named roleId. */
final class NewRoleMapper extends DelegatingEntityMapper {
    private final Set<Long> newRoles;   // added at creation and removed ten minutes later
    /** The types kept by role, found once at build: -1 for an @Id named roleId, or else its place among the @GroupKey fields. */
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

- **Decide what a type is once, in `prepare`.** GameData calls it for each entity type at build, so a load pays one
  lookup and no walk over the fields. The example goes by the name of the key field, which needs no annotation; an
  application that prefers one reads its own from `EntityField.field()`. Types kept by another key pass through.
- **Answer nothing only while the database is sure to have nothing for the key.** After a role's cached data expires,
  answering nothing would bring it back empty and later writes could conflict with stored rows. Remove the role from
  the new roles set within a period shorter than `cacheExpire`, measured from creation. Only this process may write
  the role's rows during that period, since the mapper would miss rows written by other processes.
- A key whose changes are not written yet comes back with them: the repository lays them over what the mapper returns.
- Loads run on the asking thread while the others asking for the same key wait, so an override answers from memory or
  hands the call on.

## Writing

Every `flushInterval` (1 second) a round writes what changed since the last one:

- **Give each new item a fresh id.** To replace the item at a slot, delete the old item and insert a new
  instance with its own id. When only an ordinary field such as quantity changes, update the existing
  instance with `items.update(owner, slot, Item::addOne)`. Keep the id, group and slot unchanged.
- **Changes to a row merge into one operation per round**, with its latest state, however often it changed. An insert followed by an update
  is written as one insert. An insert followed by a delete cancels out. A delete and an insert with the same id
  in the same group merge into `DELETE_INSERT`. Different ids produce two separate changes.
  A change that cannot follow the waiting one, such as an update of a deleted row,
  throws on the calling thread. A row changed while a round is writing it is written again by the next round.
  An ordinary update recorded during a replacement goes into the next round as an `UPDATE` if the replacement
  succeeds or a `DELETE_INSERT` if it is definitively rejected.
- **Types are written in parallel**, each entity type by one of `writeThreads` (4) threads at a time, so the
  changes of a row are written in order. A type's deletes are written first, so a row can take the unique value of one
  deleted in the same round. Changes go to the mapper in batches of `batchSize` (500), one operation per batch.
  The same limit applies to replacements. A group can span several batches. If a write fails or the process
  stops between batches, some rows of the group may have been saved while others still hold their old values.
- **Moving between groups.** Delete the old entity and insert a new object with the destination group and a copy
  of the data. The copy may keep the id or use a new one. A round takes grouped inserts and deletes at the same
  boundary across segments, so a later insert cannot overtake the source delete. The two calls are still separate.
  The application coordinates release and reuse of business keys such as names independently of these writes.
- **Transient failures.** When `isRetryable` returns true, the writer immediately retries the same operation once.
  An `INSERT` stays an `INSERT`. A second transient failure ends the attempt for that batch.
- **Rejected batches.** Try each row separately. A rejected row goes to `DataErrorHandler`. Other batches continue.
- **Unknown results.** If a write may already have committed and replay could do harm, the mapper or writer
  throws `UnknownWriteResultException`. The entire batch goes to the handler without retry or splitting.
  The same applies to a wrapped, suppressed or JDBC-chained unknown result, even alongside a transient error.
  Check the destination before trying such a write again.
- **Final failures.** The handler receives each failed entry once, even when no row succeeded or the retry
  rule itself failed. These entries leave the queue immediately. A long outage can therefore lose data.
  The cache stays unchanged. After a definite rejection of a single insert, the writer uses the mapper's
  verification of the id when available, otherwise it calls `EntityMapper.load`.
  If the row already exists or that check fails, further writes to that id throw
  `IllegalStateException` until GameData is rebuilt. Reconcile the conflict before restarting. Successful inserts
  need no extra lookup. Use `getOrCreate` when a single entity may already exist.
- **`flush()`** writes pending entity changes and waits for this round. It throws `DataException`
  (`DATA_SAVE_FAILED`) if this round gave up any changes. Logs are independent.
- **`close()`** refuses new changes and writes what is waiting under the same retry policy. After
  `shutdownTimeout` (30 seconds) it starts no further batches or retries, including in a round already running.
  It waits for calls already in progress and reports unattempted entries to `DataErrorHandler`. It throws
  `DATA_SAVE_FAILED` for entries given up during close, including those from rounds that started earlier.
  Previous failures are not counted again. Stop the business threads first. Logs inserted during close may be left unwritten.
  Reads still work after close. Pure writes fail before loading data. `getOrCreate` can return an existing row
  and rejects creation before invoking the factory.
- **A crash** loses changes still in memory. A slow database or an outage can leave more than one interval pending.

The `DataErrorHandler` receives a `DataFailure`: the code (`DATA_SAVE_FAILED`, or `DATA_LOG_SAVE_FAILED` for logs),
the entity type, the operation, the entity or log, and the cause. For an absent entity or an id that no longer
matches the recorded one, the handler receives the recorded id. It is
called one failure at a time. It is required, and `build` throws `IllegalStateException` without it: logging a failure
loses it, so save it where it can be written again, such as a local file.

## Logs

A `LogRepository` holds at most `logQueueCapacity` logs (100,000), including those being written. Its `LogWriter`
receives batches in insertion order. An immediate retry retains its position and capacity until it completes.
When the queue is full, `insert` returns false
and hands the log to the `DataErrorHandler`. A log is never read back, so any class will do, records included, and the
writer decides what it reads. Do not change a log once inserted.

Logs are written apart from entities: in rounds of their own, every `flushInterval`, on a thread of their own named
`game-data-log`, one log type after another. A log destination that is slow or cannot be reached, such as a log
service timing out, never delays the entities' rounds, and its failures never fail `flush()`; `flushLogs()` writes the
logs now and throws `DataException` (`DATA_LOG_SAVE_FAILED`) when some failed. `close()` writes entities and logs at
once, on threads of their own, so neither takes the other's share of `shutdownTimeout`.

Logs follow the same retry rules as entities. For example, a writer can recognize HTTP 503 as a reason to
retry the whole batch once. If a request times out and the server could already have appended the logs, use
`UnknownWriteResultException` unless replay is safe.

```java
class LogService implements LogWriter {
    public void write(Class<?> logType, List<Object> logs) throws Unavailable { ... }
    public boolean isRetryable(Throwable failure) { return failure instanceof Unavailable || LogWriter.super.isRetryable(failure); }
}
```

## The database directly

The application keeps the `DataSource` or `MongoDatabase` it gave the mapper and uses it as it likes, such as for an
admin backend's queries and reports; the framework wraps none of it. Memory owns the data the repositories hold, and
the database follows it a round behind:

- **To read the newest state**, call `flush()` first.
- **Change the rows repositories hold only through the repositories**, on the server that holds them, never with SQL
  or a driver call: the next round writes memory's version of a row over whatever the database has. Tables no
  repository registers are the application's to change as it likes.

## Stats

`data.stats()` reads, from any thread, what each repository holds and what the rounds did with it since build, cheap
enough to read every few seconds and hand to the application's monitoring:

```java
for (EntityStats stats : data.stats().entities())
    if (stats.waiting() > 100_000) alert(stats.entityType().getSimpleName() + ": " + stats.waiting() + " changes waiting");
```

| `EntityStats` | |
| --- | --- |
| `cached` | entities in memory, or groups for a GroupRepository, as Caffeine estimates it |
| `waiting` | changes waiting to be written, the round in progress included: one that keeps growing means the database falls behind |
| `written`, `failures`, `dropped` | since build: changes written, writes that failed (tried again or not), changes handed to the DataErrorHandler |
| `cache` | Caffeine's `CacheStats`: hits, misses, loads, failed loads, load time and evictions; `minus` gives what changed between two reads |

`LogStats` has `queued` (including the current batch), `written`, `refused` (by a full queue), `failures` and `dropped`. Each number is read on its
own, so they need not be from the same instant.

## Metrics

The counters `managame.data.write.rounds` and `managame.data.write.round_nanos` report the number and total
duration of nonempty rounds by `writer` (`entity` or `log`). Compare their deltas with the backlog to see whether
writing keeps up.

`metrics(Metrics)` reports the same numbers to the application's monitoring, through common's `Metrics`, which the
application binds to its backend as it bridges `System.Logger`; `Metrics.noop()` by default. Everything is counted
already, by the caches, the change sets and the log queues, and read when the backend collects, so a read, a change or
a write costs what it did without metrics. `close()` removes the meters.

By entity repository, with the tag `entity` for the entity class's name:

| Metric | Kind | Tells |
| --- | --- | --- |
| `managame.data.changes.waiting` | gauge | Changes waiting to be written, the round in progress included: one that keeps growing means the database falls behind |
| `managame.data.changes.written` | counter | Changes written |
| `managame.data.changes.write_failures` | counter | Failed write attempts, including a failed batch and each failed retry or individual write |
| `managame.data.changes.dropped` | counter | Changes given up on and handed to the `DataErrorHandler`: data lost unless the handler keeps it |
| `managame.data.cache.entries` | gauge | Entities in memory, or groups for a GroupRepository, ids remembered as missing among them |
| `managame.data.cache.hits`, `managame.data.cache.misses` | counter | Reads answered from memory, and those that were not |
| `managame.data.cache.loads`, `managame.data.cache.load_failures` | counter | Successful and failed cache loads, including loads answered without a database query |
| `managame.data.cache.load_nanos` | counter | Total time spent loading cache entries, including failed loads |
| `managame.data.cache.evictions` | counter | Entities or groups that left memory unused |

By log repository, with the tag `log` for the log class's name:

| Metric | Kind | Tells |
| --- | --- | --- |
| `managame.data.logs.queued` | gauge | Logs waiting in the queue: near `logQueueCapacity`, the destination falls behind |
| `managame.data.logs.written` | counter | Logs written |
| `managame.data.logs.refused` | counter | Logs refused by a full queue, which went to the `DataErrorHandler` |
| `managame.data.logs.write_failures` | counter | Writes that failed, tried again or not |
| `managame.data.logs.dropped` | counter | Logs a round gave up on and handed to the `DataErrorHandler` |

## Your own EntityMapper

During preparation, `EntityType.preloaded()` tells a mapper whether the repository loads all rows at startup.

An `EntityMapper` (in `cn.managame.data.spi`) serves the entity types registered with it: `prepare(EntityType)` once
per type at build, `load` by id or `loadGroup` by group on demand, and `loadTable` at build for preloaded repositories
(the default implementation throws and fails the build). In `write(type, operation, batch)`, each `Change` gives the
entity's id and the entity to read. Use `change.id()` for deletes and `change.value(type, field)` to encode a row.
Repository changes return the recorded id, group and map key fields, and read ordinary fields from the live entity.
`EntityType` lists the saved fields and keys and creates new instances.
`EntityField` exposes the Java field, accessors and the decoding type `valueType()`. When preparing a mapping,
use `initialClass()` for the class of the initial value (null for an uninitialized reference) and `primitiveDefault()`
for a primitive's boxed default (null for a reference). Both come from the same sample instance.
`valueType()` resolves inherited collection parameters at build time. For a specialized collection, decode its
concurrent base type and pass it to `EntityField.set` to populate the constructor's instance.
Nested `Map`, `List` and `Set` interfaces decode
into `ConcurrentHashMap`, `CopyOnWriteArrayList` and `CopyOnWriteArraySet` respectively. For example, the
values of a `Map<String, List<Long>>` decode into `CopyOnWriteArrayList<Long>`.

Use a transaction per batch or write each row idempotently so a retry is safe. Both built-in mappers reject
an UPDATE of a missing row. Create new rows with `insert` and assign unique ids in the application.
For an ordered INSERT, `InsertFailureException` can report a confirmed prefix and provide the original
encoded documents for retries. On a definite rejection, only unconfirmed rows are tried individually.
An update recorded meanwhile is written in the next round.
After checking a rejected individual insert, a mapper can use `InsertFailureException(cause, idCheck, retryCheck)`
to retry just the lookup. `IdCheck.PRESENT` and `FAILED` block subsequent writes to that id, while `ABSENT`
leaves it usable. The original constructor leaves the check to the writer.
`isRetryable` starts from
`RetryableFailures.isRetryable`. It checks general JDBC, network and timeout exceptions, including nested and
suppressed causes. The database adapters recognize their own error codes and driver exceptions. Custom mappers
that previously relied on the default to recognize MySQL error numbers or MongoDB exception names must now
classify those errors themselves or delegate to the corresponding mapper. Use
`RetryableFailures.isRetryable(failure, predicate)` to include backend-specific checks in the same traversal.
Without transactions, use idempotent writes such as setting absolute values by id. Increments can be applied twice.

To change what an existing mapper does for some calls, extend `DelegatingEntityMapper` around it rather than write a
mapper anew: it hands on every call, `isRetryable` and `loadTable` among them, and the application overrides the ones it
answers itself, as in [Skipping loads of new data](#skipping-loads-of-new-data).

## Configuration

| Setting | Default | |
| --- | --- | --- |
| `repositories(EntityMapper, Collection)` | | entity repositories and the mapper that keeps them |
| `logRepositories(LogWriter, Collection)` | | log repositories and the writer that writes them |
| `flushInterval` | 1 s | delay between write rounds |
| `batchSize` | 500 | changes or logs per batch |
| `writeThreads` | 4 | entity types written at once; logs have a thread of their own |
| `cacheExpire` | 30 min | how long an unused entity or group stays in memory |
| `shutdownTimeout` | 30 s | time allowed to start writes during close |
| `logQueueCapacity` | 100,000 | logs one LogRepository holds waiting |
| `errorHandler` | required | receives what is given up on, to save it |
| `metrics` | `Metrics.noop()` | where the repositories report, see [Metrics](#metrics) |

`build` reads every entity class and lets each mapper and writer prepare before anything starts: a class that does not
fit throws `IllegalArgumentException`, a missing setting `IllegalStateException`, and what a mapper or writer throws
while preparing comes out as it is. A load that fails throws `DataException` (`DATA_LOAD_FAILED`).

## Threads

Business threads read, load what is not in memory and record changes; one thread named `game-data` starts the entities'
rounds and drops expired entries, `game-data-write-N` write the entity types of a round, and `game-data-log` writes the
logs in rounds of its own. Changes use 64 locks per entity type. A group holds the first pending change directly
and allocates a map when a second id changes. If a grouped insert or delete arrives
during collection, the business thread captures only that group's pending changes. The writer scans the
rest of the segment. No segment lock is held during database I/O.

## Logging

Through `System.Logger`, so any backend can take it; see the workspace README.

| Logger | Logs |
| --- | --- |
| `cn.managame.data` | INFO: GameData started (its repositories, interval and write threads), each table preloaded with its rows and time, and closed. DEBUG: each repository, each write round that had something to do (written, dropped, time). WARNING: an immediate retry with the cause. ERROR: a round or a DataErrorHandler that failed. |

## Build and test

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

Install managame-common first. The tests run against an in-memory `EntityMapper` that behaves as a database does
(copies of rows, all-or-nothing batches, duplicate ids and missing rows refused) and can be made unreachable, lose an
acknowledgement or refuse bad rows. They cover:
- writing inserts, updates and deletes; loading once and keeping the entity; remembering ids that do not exist;
- a row changed many times written once, inserted and deleted written not at all, deleted and inserted replaced;
- groups: loading, changing, keys of several fields, an expired group coming back with its unwritten changes, an item
  moved to another slot or to another group with its id coming back where it is now, replacements split at
  the batch limit and retried individually on rejection;
- one load for threads asking for the same id or group at once; unused entries leaving memory, and an expired entity
  coming back unwritten as the same instance;
- retrying a failed load on the next read.
- stats: changes waiting, written, failed and dropped, cache hits, misses and loads, logs queued, refused and written;
- preloaded repositories: the whole table read at build and no read asking the database after, `all()`, changes as
  usual, no expiration, a mapper without `loadTable` failing the build;
- log order, capacity during retries, refusal of excess logs and independent entity writes during a log outage
- immediate retries, isolation of rejected rows, uncertain commits, changes made during an insert,
  and failure reporting during flush and close
- a mapper around the mapper (`DelegatingEntityMapper`): nothing read for a new role, by `get`, `getOrCreate`
  or a group, the database read for other roles, for types not kept by role and again once the role is no longer new,
  unwritten changes kept through cache expiration, everything not overridden handed on;
- the build refusing classes and registrations that do not fit, passing on what a mapper throws, and taking
  repositories as a collection;
- business threads changing players and their items while rounds write every few milliseconds.
