English | [中文](README.zh-CN.md)

# managame-rpc

Calls and notifies between the processes of a game server cluster, over TCP. It stands on its own, on
managame-network and managame-common. What messages mean, how they are encoded and which thread handles them is
the application's.

- **`RpcNode`** is this process; a process that talks to no other needs none. Every node may dial others, and a
  node that listens may also be dialed. Between two nodes only one side dials; a node that does not listen can
  only dial.
- **`RpcPeer`** is another node, one to one with the process running it, known by its node id whichever side
  dialed. Once connected, both sides call and notify each other alike over the same connections. A peer may have
  several connections.

## Quick start

Node 1 is a world server and listens; node 2 is a game server that does not listen and dials node 1.

```java
// node 1
RpcNode world = RpcNode.builder()
        .nodeId(1).listen(7001)
        .handler((rpcPeer, connection, msg) -> {
            if (msg instanceof RpcRequest request && request.command() == RANK_OF)
                rpcPeer.reply(connection, RpcResponse.of(request.requestId(), rankOf(request.body())));
        })
        .start();

// node 2
RpcNode game = RpcNode.builder().nodeId(2).start();
RpcPeer worldPeer = game.createPeer(1, new InetSocketAddress("10.0.0.1", 7001));
worldPeer.call(RpcRequest.of(RANK_OF, playerId, body), (request, response) -> {
    if (response.isSuccess()) show(request.routeKey(), response.body());
    else log.warn("rank failed: " + response.code());
});
```

Node 1 can call node 2 back over the connections node 2 dialed: `world.peer(2).notify(RpcNotify.of(MAIL, playerId, body))`.

## Messages

| Record | Fields |
| --- | --- |
| `RpcRequest` | `requestId`, `deadline`, `command`, `routeKey`, `businessType`, `businessId`, `metadata`, `body` |
| `RpcNotify` | `command`, `routeKey`, `businessType`, `businessId`, `metadata`, `body` |
| `RpcResponse` | `requestId`, `code`, `metadata`, `body` |

- Every field but `requestId`, `deadline` and `code` is the application's and travels as is: `command` says what
  is asked, `businessType` and `businessId` whom it is about, `metadata` (common's `Metadata`) anything else, such
  as a trace id or the caller's identity. The node itself reads only `routeKey`, to pick the connection.
- `requestId` and `deadline` are the calling node's. `RpcRequest.of(...)` leaves them 0 and the call assigns
  both. The callee answers with an `RpcResponse` under the same id.
- `deadline` is a `System.nanoTime()` value of the process holding the request, when the caller stops waiting.
  It travels as the time left, so the two clocks need not agree; the callee can check `request.isExpired()` before
  running a queued request. If the deadline has passed when the sender starts encoding, it releases the request
  without sending it. Timing out cannot recall a request already sent.
- `RpcResponse.of(requestId, [metadata,] body)` is a success (code 0); `RpcResponse.failure(requestId, code[, metadata,
  body])` a failure, with a positive code. Its metadata and body say what the code alone cannot, such as the values
  its message shows, in the application's format.
- Bodies are Netty `ByteBuf`s; the three records are reference-counted through them, like Netty's own messages.

## Calls

| Method | Outcome |
| --- | --- |
| `peer.call(request, callback)` | `callback.onResponse(request, response)` exactly once, using the node's timeout |
| `peer.call(request, timeout, callback)` | the same, using the supplied `timeout` |
| `peer.notify(notify)` | no answer; returns network's `WriteStatus`: `ACCEPTED`, `NOT_WRITABLE` when the connection is busy, `INACTIVE` when no connection is up, the peer was removed or the node closed |
| `node.broadcast(peers, notify)` | one notify to each peer, all sharing one body; returns how many accepted it |

If a broadcast reaches a null peer, it stops and throws `NullPointerException`. Earlier sends stand.
The node releases its reference to the notify even on failure.

### Which connection

A peer has as many connections as the dialing side opens, each in a slot of its own; both sides know every
connection's slot from its handshake.

1. Keys from zero through `connections - 1` select that slot directly. Other keys use multiplicative hashing
   so that ids with fixed low bits spread across connections. This changes the slot for some keys compared
   with the former remainder rule. The peer receives the original key. As long as the slot is up, calls and
   notifies with one key stay on it and arrive in order.
2. While that connection is down, its keys go on the next slot's connection that is up. Only the keys of the lost
   slot move. When the slot comes back its keys return, and at that moment a message on the stand-in connection
   may still be overtaken by one on the slot's own.
3. With no connection up, a call fails with `RPC_UNAVAILABLE` and a notify returns `INACTIVE`.

A busy connection does not hand its keys to another, which would reorder them each time it becomes busy: a call
fails with `RPC_OVERLOADED` and a notify returns `NOT_WRITABLE`.

### Callbacks

- The callback gets back the request it answers, with the id and deadline the call assigned but without its body.
  Its command says how to decode the answer, and its route key, business and metadata are what the application
  builds its context from, without capturing anything. Decode in the callback, then hand the work to the thread
  the application picks:

  ```java
  peer.call(RpcRequest.of(RANK_OF, playerId, body), (request, response) -> {
      Object rank = response.isSuccess() ? protocol.decode(request.command(), response.body()) : null;
      executorOf(request.routeKey()).execute(() -> showRank(request.routeKey(), rank, response.code()));
  });
  ```

  An application usually writes such an adapter once and passes it to every call; it is also where to measure
  calls, as it is made when the call starts.
- A callback never runs on the calling thread inside `call`, not even for a call that fails before it is sent:
  that one runs on one of the node's dialing EventLoops, picked by the route key. It must not block.
  The node logs callback failures, including assertion errors, and continues delivering the remaining results.
- **Waiting calls belong to the peer**, under request ids of its own, not to any connection. An answer ends its
  call on whichever connection of the instance it comes, so a call outlives the connection it went out on: when
  that connection drops while others stay up, the callee's answer takes one of them. **When the peer's last
  connection closes**, as when its process crashed or stopped, the waiting calls fail at once with
  `RPC_UNAVAILABLE` rather than wait out their timeouts: answers written while no connection is up are lost
  anyway. A call ends when its answer arrives, when it times out, when the peer's last connection closes, when a
  new instance of the peer replaces the one asked, or when the peer is removed or this node closed.
  If a call ends before its timeout is registered, registration cancels that timeout immediately.
- The caller checks its monotonic deadline when it processes an answer. If the deadline has passed, the
  call fails with `RPC_TIMEOUT` even if the time wheel has yet to run. The 10 ms wheel expires calls still
  waiting. Thread scheduling can delay the callback. A late answer counts as unmatched and contributes no latency sample.
- Nothing about the network throws. The callback receives the callee's answer, which may carry a failure code of
  the callee's, or one of these:

| Code | When |
| --- | --- |
| `RPC_UNAVAILABLE` | No connection is up, the peer's last connection closed while the call waited, a new instance of the peer replaced the one asked, or the peer was removed or this node closed: the peer is not there, so try another node |
| `RPC_OVERLOADED` | The connection is too busy, or `maxPendingCalls` calls wait already: the peer is there, and asking it more only makes it worse, so slow down |
| `RPC_TIMEOUT` | No answer within the timeout (5 seconds by default), also when the request or its answer was lost with a connection that closed while another stayed up |
| `RPC_PROTOCOL_ERROR` | The answer was larger than the callee's largest frame |
| `RPC_HANDLER_ERROR` | The callee's handler threw |
| `HANDLER_NOT_FOUND` | The callee has no handler |

**A failed call is not a call that did not run.** After `RPC_TIMEOUT` the request may well have reached the peer
and run. Make an operation across servers idempotent before retrying it, for example with an operation id in the
metadata that the callee remembers.

## Handling messages

Every request and notify from a peer goes to the application's one `RpcHandler`:

```java
RpcHandler handler = (rpcPeer, connection, msg) -> {
    switch (msg) {
        case RpcRequest request -> {
            Object query = protocol.decode(request.command(), request.body());   // decode here
            executor.execute(() -> {                                              // answer later, elsewhere
                if (request.isExpired()) return;                                  // the caller gave up
                rpcPeer.reply(connection, RpcResponse.of(request.requestId(), protocol.encode(handle(query))));
            });
        }
        case RpcNotify notify -> handle(rpcPeer, protocol.decode(notify.command(), notify.body()));
        default -> {}
    }
};
```

- `rpcPeer` is the node that sent the message, for instance to call it back; `connection` is the network
  `Connection` it came on. Answer a request by handing that connection and an `RpcResponse` under its `requestId`
  to `rpcPeer.reply`, at once or later from any thread. Only the first answer counts; the caller drops later ones.
- **`rpcPeer.reply(connection, response)`** writes the answer even when the connection is busy: the work behind it is
  done, and dropping it would leave the caller unsure whether it was. When that connection has closed by then, it
  tries another connection of the same running instance while the peer has stayed connected. Once the last
  connection closes, pending calls fail with `RPC_UNAVAILABLE`. A late reply on the old connection returns
  `INACTIVE` and releases the response even after the peer reconnects. An answer larger
  than this node's largest frame goes out as `RPC_PROTOCOL_ERROR` instead.
  Passing a null connection releases the response and throws `NullPointerException`.
- Handshakes, heartbeats and answers to this node's own calls never reach the handler: the node handles them,
  and each answer goes to its call's callback.
- The handler runs on the connection's EventLoop, in the order messages arrived on it, and must not block.
- When it throws, a request not yet answered fails with `RPC_HANDLER_ERROR`; for a notify the exception is logged.
  A node without a handler answers requests with `HANDLER_NOT_FOUND` and drops notifies.
- The same handler hears peers connect and disconnect, see [Connecting and disconnecting](#connecting-and-disconnecting).

## Reference counting

Bodies are Netty `ByteBuf`s and are never copied on the way. The three records follow Netty's rules:

1. **What is handed to the node becomes the node's**: the request passed to `call`, the notify passed to `notify`
   or `broadcast`, the answer passed to `reply`. The node releases them once sent, also when they cannot be sent
   or the call throws for a bad argument. Do not use them afterwards.
2. **What the node hands over lives for the method**: the message in `handleMessage` and the answer in
   `onResponse` are released when the method returns. To keep one longer, for example to use it on another
   thread, `retain()` it first and `release()` it when done.
3. **The request in a callback has an empty body**: it was released once sent; every other field is there.
4. **Retain a received message before passing it on**, for example a gateway forwarding a request to the next
   node: rules 1 and 2 each release it once.

## Peers and membership

The application drives membership from its own configuration or service discovery.

- **`node.createPeer(id, address[, connections])`** dials a node with one or more connections and returns its
  peer at once. Each connection is dialed again whenever it fails or closes, from 100 ms doubling up to 10 seconds
  by default (`redialDelay`), and from 100 ms again once a connection has stayed up for those 10 seconds, so a node
  refused in its handshake dials ever less often. The actual delay varies by up to 20% from this base within the
  configured bounds. Equal bounds keep the interval fixed.
  If an EventLoop rejects an initial dial, `createPeer` throws, cancels the other dials in that attempt
  and leaves the ID available for another attempt. The node publishes the peer only after all initial
  dials have been scheduled. A remote node being offline still triggers normal retries.
- **A node that dials in** joins by the id in its handshake. When all its connections are gone, its peer stays
  known, and the node dialing in again rejoins the same `RpcPeer` instance.
- **`node.removePeer(id)`** forgets a peer, dialed or dialing in: its waiting calls fail with `RPC_UNAVAILABLE`,
  dialing stops and its connections close. The node dialing in afterwards joins as a new peer. Peers that dial in
  stay known until removed, so a cluster whose nodes come and go under new ids removes them as service discovery
  sees them leave. The node keeps the request ID sequence for each peer ID until shutdown. Recreating a peer
  continues that sequence so a reply already in transit cannot complete the new peer's first call.
  The id stays reserved until the last connection has closed and `onDisconnected` has returned. A concurrent
  removal returns false. Reuse the id after the successful removal returns.
- **`node.peer(id)`** is the peer with that id or null; **`node.peers()`** a snapshot of all.

### Connecting and disconnecting

Before dispatch each frame is checked against the peer's current session and connection slot. Frames still
waiting on an old connection are discarded after replacement or removal, even if the socket is still active.
Replies for an expired session are released and return `INACTIVE`. Already dispatched work may overlap a
restart. Capture any identity needed by asynchronous work in the handler.

Every node hears its peers come and go, whichever side dialed, through the `RpcHandler` that receives their
messages. It has two more methods, which do nothing unless implemented, so a handler that only receives stays a
lambda:

| Method | When |
| --- | --- |
| `onConnected(rpcPeer)` | The first connection of the peer completed its handshake |
| `onDisconnected(rpcPeer)` | The peer's last connection closed, also when it was removed, this node closed or a new instance took over |

A handler that keeps something for its peers is a class, and `onDisconnected` is where it clears what it kept for
the one that left, whether that node stopped, crashed or lost its network:

```java
final class WorldEntry implements RpcHandler {
    @Override public void handleMessage(RpcPeer rpcPeer, Connection connection, Object msg) { ... }

    @Override public void onDisconnected(RpcPeer rpcPeer) {           // on an EventLoop: hand the work on
        int gameServer = rpcPeer.nodeId();
        executor.execute(() -> world.removePlayersOf(gameServer));    // its players leave the world with it
    }
}
```

A peer that loses some of its connections stays connected, with no event; its keys take the connections left.
`peer.isConnected()` is true while at least one connection is up. The two methods never overlap for one peer and
come in order, on the EventLoop of the connection that changed, and must not block. They may call, notify and
answer any peer. Calls, notifies and answers take no lock. Further connections do not repeat `onConnected`.
Check `connectionCount()` if the application needs all slots ready. During replacement, `onDisconnected` sees
the departing incarnation and metadata with zero connections. Capture these values in the callback before
handing work to another thread. The node logs and counts failures of either callback. A failed disconnect
callback does not interrupt pending calls' completion or peer cleanup.

### Starting up

A call to a peer not yet connected fails at once with `RPC_UNAVAILABLE`, off the calling thread; nothing is
queued. A node that must reach another before it serves, such as a game server registering with the world server
before letting players in, starts that work when it hears that node connect:

```java
@Override public void onConnected(RpcPeer rpcPeer) {
    if (rpcPeer.nodeId() == WORLD) executor.execute(this::registerAndOpen);
}
```

### Restarts

Each running instance of a node has an **incarnation**: its start time in milliseconds times 1000 plus a random
number, sent in every handshake. `node.incarnation()` is this node's, `peer.incarnation()` the peer's.

- The incarnation tells a restart from a reconnect. After a restart it differs and what this node knew about the
  peer, such as the players on a game server, is gone; after a reconnect it is the same and all of that still holds.
  An application that keeps such state keeps the incarnation with it:

  ```java
  @Override public void onConnected(RpcPeer rpcPeer) {
      Long last = seen.put(rpcPeer.nodeId(), rpcPeer.incarnation());
      if (last != null && last != rpcPeer.incarnation()) clearPlayersOn(rpcPeer.nodeId());
  }
  ```

- **One instance of a peer is connected at a time.** A newer instance replaces the connected one: the old one's
  connections close and its waiting calls fail with `RPC_UNAVAILABLE` at once, as it can no longer answer them.
  Two processes started with one id therefore do not share the traffic. An older instance dialing while a newer
  one is connected is refused. This relies on the machines' clocks roughly agreeing.

### What a node is for

A node does not know service types; those are the application's. Each node puts what its peers should know in its
handshake metadata, and the application groups peers:

```java
static final MetadataKey<Integer> SERVICE = MetadataKey.intKey(1);

RpcNode game = RpcNode.builder().nodeId(101)
        .metadata(Metadata.builder().put(SERVICE, GAME).build())
        .start();

// in the world server's handler: group peers by what they say they are
Map<Integer, Set<RpcPeer>> byService = new ConcurrentHashMap<>();

@Override public void onConnected(RpcPeer rpcPeer) {
    byService.computeIfAbsent(rpcPeer.metadata().get(SERVICE), s -> ConcurrentHashMap.newKeySet()).add(rpcPeer);
}

@Override public void onDisconnected(RpcPeer rpcPeer) { byService.get(rpcPeer.metadata().get(SERVICE)).remove(rpcPeer); }
```

Which node of a group serves a key is the application's too: modulo, hashing, or a lookup such as "the game
server this player is on".

### Who dials whom

Two nodes must not dial each other: the node dialing in is refused when the other dials it, and `createPeer` for a
node that dials in throws `IllegalStateException`. When both listen, agree on a rule every node follows, such as
"lower tiers dial upper ones" (gate → game → world) or "the lower id dials".

### Going offline

There is no goodbye in the protocol. A node that goes offline as planned says so itself, in a notify of the
application's or through service discovery, so that its peers stop sending it new work; it finishes what it has,
answers what it was asked, and then calls `node.close()`.

- **`node.close()`** stops listening and dialing, fails every waiting call with `RPC_UNAVAILABLE` and closes every
  connection, so that peers see the node leave. Calls made afterwards fail too, and answers still to come no
  longer reach their callers. What was written before, such as the last answers, is flushed as each connection
  closes; only what a busy connection's socket cannot take at that moment is lost. It blocks until done; calling it
  again does nothing.
  Once closing starts, the node discards frames awaiting dispatch, and `reply` releases new responses and
  returns `INACTIVE`, even while sockets are still open. A handshake still in authentication cannot register
  a new peer or its meters.

## Admission

An `RpcAuthenticator` decides from each handshake whether the node on the other side may join, on every connection
in either direction; false closes the connection, and a node refused while dialing in leaves no peer behind. The
handshake is plain data, so a secret in its metadata keeps out mistakes, such as a test server dialing a live
cluster, not attackers.

```java
RpcNode.builder()
        .metadata(Metadata.builder().put(CLUSTER, "live").build())
        .authenticator((connection, nodeId, metadata) -> "live".equals(metadata.get(CLUSTER)))
```

## Back pressure and limits

- A connection with more data queued than its high water mark is busy. The mark is
  `DEFAULT_WRITE_BUFFER_WATER_MARK` (1 MiB low, 4 MiB high) unless a bootstrap sets Netty's `WRITE_BUFFER_WATER_MARK`.
  A busy connection refuses new calls (`RPC_OVERLOADED`) and notifies (`NOT_WRITABLE`) at once.
  It still accepts answers from `reply`, so queued bytes can exceed the high water mark. Messages from other threads
  count by their size while they wait for the connection's EventLoop: the node sets an estimator that knows calls,
  notifies and answers, unless a bootstrap sets Netty's `MESSAGE_SIZE_ESTIMATOR`.
- **A callee pushes back by pausing reads.** The handler returns at once and the socket is read empty, so TCP
  alone never slows a peer that sends faster than this node's application handles. When its queues run full, the
  application turns off Netty's own switch on the connection the messages come on, and turns it back on once it
  has caught up:

  ```java
  ((NettyConnection) connection).channel().config().setAutoRead(false); // true again to resume
  ```

  The peer's connection then fills and turns busy: its notifies return `NOT_WRITABLE` and its calls fail with
  `RPC_OVERLOADED`. Pause briefly: a side that reads nothing for three heartbeat intervals closes the connection.
  Pausing also delays replies and heartbeats on that connection.
- At most `maxPendingCalls` calls to one peer wait for their answer at a time (4096 by default); more fail with
  `RPC_OVERLOADED` until some end. The table reserves spare slots to keep lookups short under load.
  By default it holds 8192 references per peer, about 32 KiB with four-byte references.
  Local refusals still schedule callbacks outside this table. If `eventloop.pending_tasks` rises while
  `calls.pending` stays flat, slow down before encoding new calls. Release admission permits in the callback's
  `finally` block and on synchronous submission errors. Avoid retrying each refusal immediately.
- Startup rejects a handshake that would exceed the node's frame limit. Allow 24 bytes plus the encoded metadata.
- Each node sends and receives frames up to its `maxFrameLength`, and the nodes of a cluster use the same value: a
  larger frame arriving closes the connection. A call or notify larger throws `IllegalArgumentException`, after its
  release; an answer larger goes out as `RPC_PROTOCOL_ERROR` instead.

### Limiting calls with large answers

If `managame.rpc.peer.write_queue_bytes` stays high while `managame.rpc.replies.busy` grows on the callee,
limit the number of outstanding calls on the caller. For example, the following applies a limit of 32
to each peer independently. Excess calls reach the usual callback with `RPC_OVERLOADED`.

```java
RpcNode node = RpcNode.builder().nodeId(2).maxPendingCalls(32).start();
RpcPeer peer = node.createPeer(1, address);
```

The limit covers all commands. To limit only requests with large replies, the application can use
[`Semaphore.tryAcquire()` before encoding](src/test/java/cn/managame/rpc/RpcNodeTest.java) as in
`limitOnlyCallsWithLargeReplies`. A timeout cannot recall remote work. Bound retries too.
For different response sizes, charge permits in units of expected reply bytes, rounding up.
For example, a 64 KiB reply costs four 16 KiB permits. Neither limit puts a hard byte cap on the write queue.

## Handshake and heartbeat

- **Handshake.** Each side sends a handshake with its protocol version, node id, incarnation and metadata; the
  dialing side sends first, naming also the connection's slot and how many connections it opens. Until the
  handshake completes, only a handshake is accepted; any other frame closes the connection. A connection is
  refused and closed, with a warning logged, when:
  - the two speak different protocol versions;
  - the dialed node is not the one `createPeer` named (it is then dialed again);
  - the handshake reply changes the slot or the number of connections specified by the dialing side;
  - the node dialing in claims this node's id, names a slot beyond its connections, or is one this node dials;
  - this node is closed;
  - the authenticator refuses it;
  - it is an older instance of a peer while a newer one is connected.
- If either side cannot submit its handshake for writing, it closes that connection. The dialing side retries
  as usual. A refused write cannot trigger `onConnected`, replace a live instance or fail that instance's pending calls.
- **Heartbeat.** It is the dialing side's: every heartbeat interval (5 seconds by default) it sends a heartbeat,
  which the other side answers at once. Every interval of its own, each side looks at whether anything arrived
  since it last looked; nothing three times in a row closes the connection, such as one to a machine that went
  down without closing it. The nodes of a cluster therefore use the same interval. A connection this node dialed
  is then dialed again. A connection that never completes its handshake is closed by the same rule. Reads are
  only marked, with no timestamp per message.

One time wheel per node, ticking every 10 ms, does all of its timing: each call's timeout and each connection's
heartbeat. The heartbeat itself runs on the connection's EventLoop.

## Observability

- `peer.pendingCount()`: the calls to the peer waiting for their answer.
- `peer.connectionCount()`, `peer.isConnected()`, `peer.incarnation()`, and the peers the handler hears connect and disconnect.
- Every call's outcome reaches its callback with the request it answers; an application measures latency, timeouts
  and failures by peer and command in its own callback adapter, for whatever monitoring it uses.
- `metrics(Metrics)` reports what goes through the node, what fails and what it holds. Latency metrics reuse
  the clock reading from the deadline check. The default `Metrics.noop()` adds no clock reads.
  Runtime exceptions from registering, updating or closing meters do not
  interrupt delivery, callbacks or shutdown. The node logs the first such failure.

By peer, with the tag `node` for the peer's id:

| Metric | Kind | Tells |
| --- | --- | --- |
| `managame.rpc.peer.connections` | gauge | Is the peer there? Its connections up |
| `managame.rpc.peer.disconnects` | counter | Connections to it that closed: a line that flaps |
| `managame.rpc.peer.restarts` | counter | New instances of it that replaced the one known |
| `managame.rpc.peer.write_queue_bytes` | gauge | Bytes queued for its connections: above zero for long, it reads too slowly |
| `managame.rpc.calls.sent` | counter | Calls accepted for writing, including any that later time out in the write queue. Slot probes and refusals do not count |
| `managame.rpc.calls.pending` | gauge | Is the peer keeping up? Calls waiting for its answer |
| `managame.rpc.calls.latency_bucket` | counter | Calls it answered within `le` milliseconds, success or failure, with the tag `le`: `0.5`, `1`, `5`, `10`, `50`, `100`, `500` or `+Inf`, which counts them all. A call that timed out or failed on this node is not in it |
| `managame.rpc.calls.latency_nanos` | counter | How long those calls took in all; its difference between two readings, over that of `le="+Inf"`, is their mean |
| `managame.rpc.calls.failed` | counter | Calls that failed, with the tag `code`: `RPC_UNAVAILABLE`, `RPC_OVERLOADED`, `RPC_TIMEOUT`, `RPC_HANDLER_ERROR` or `RPC_PROTOCOL_ERROR`. An application's own codes are its own to count |
| `managame.rpc.notifies.sent` | counter | Notifies a connection accepted |
| `managame.rpc.notifies.refused` | counter | Notifies refused, with the tag `status`: `NOT_WRITABLE` or `INACTIVE` |
| `managame.rpc.requests.received`, `managame.rpc.notifies.received` | counter | What it sent this node |
| `managame.rpc.handler.failed` | counter | Times this node's handler threw on what it sent, or on hearing it connect or disconnect |
| `managame.rpc.replies.lost` | counter | Answers no connection of its instance could take |
| `managame.rpc.replies.busy` | counter | Replies accepted when the connection was already unwritable just before submission |
| `managame.rpc.replies.unmatched` | counter | Received answers with no waiting call, including late and duplicate answers |

For the node, with no tag but where said:

| Metric | Kind | Tells |
| --- | --- | --- |
| `managame.rpc.bytes.read`, `managame.rpc.bytes.written` | counter | Bytes of RPC frames on all its connections |
| `managame.rpc.handshakes.refused` | counter | The `reason` tag is `protocol`, `version`, `identity`, `admission`, `instance`, `write` (local handshake write refused) or `closed` |
| `managame.rpc.connections.heartbeat_lost` | counter | Connections closed because nothing arrived for three heartbeat intervals |
| `managame.rpc.timer.pending` | gauge | Timeouts waiting on the time wheel |
| `managame.network.eventloop.pending_tasks` | gauge | Tasks waiting on the EventLoop furthest behind, tagged `group`: `rpc`, and `rpc-accept` when accepting runs on EventLoops of its own |

`NetworkMetrics.directMemory(metrics)` in managame-network reports Netty's direct memory; an application binds it once
for the whole process.

## Threads

| What | Runs on |
| --- | --- |
| `RpcHandler.handleMessage`, `RpcAuthenticator` | the connection's EventLoop, in arrival order |
| `RpcHandler.onConnected`, `onDisconnected` | the EventLoop of the connection that changed |
| `RpcCallback` | The receiving EventLoop handles answers, including those it finds expired. The time wheel handles timeouts it detects. A dialing EventLoop chosen by route key handles failures before sending. The affected connection's EventLoop handles a last disconnect or a replacement by a new instance. The thread removing a peer or closing the node handles those failures. Never inline inside `call` |
| `call`, `notify`, `broadcast`, `reply`, `createPeer` | any thread |
| `removePeer`, `close` | any thread but the node's EventLoops, and for `close` its time wheel (they block until connections close; there they throw `IllegalStateException`) |

None of them may block: business logic belongs on the application's own threads, such as its `GameRuntime`.

## Configuration

| Builder method | Default | Meaning |
| --- | --- | --- |
| `nodeId(int)` | required | This node's id, unique in the cluster |
| `metadata(Metadata)` | empty | What this node tells every peer in the handshake |
| `listen(port)` / `listen(InetSocketAddress)` | none | Lets other nodes dial this one; port 0 binds an ephemeral port (`node.port()`) |
| `handler(RpcHandler)` | requests fail with `HANDLER_NOT_FOUND` | Handles what peers send, and hears them connect and disconnect |
| `authenticator(RpcAuthenticator)` | admit all | Decides who may join |
| `bootstrap(Bootstrap)` / `serverBootstrap(ServerBootstrap)` | the node's own EventLoops | Netty bootstraps for dialing and listening: EventLoops, channel type, socket options. The handler is the node's; what is unset is filled in on a copy |
| `redialDelay(min, max)` | 100 ms, 10 s | How long a dialed connection waits before dialing again |
| `timeout(Duration)` | 5 seconds | Default time from starting a call until the caller must process the answer |
| `heartbeatInterval(Duration)` | 5 seconds | How often a dialed connection sends a heartbeat; three intervals without data close a connection. The same on every node of a cluster |
| `maxFrameLength(int)` | 8 MiB | The largest frame this node sends and receives, its length field included. The same on every node of a cluster |
| `maxPendingCalls(int)` | 4096 | How many calls to one peer may wait for their answer at a time |
| `metrics(Metrics)` | `Metrics.noop()` | Where the node reports, see [Observability](#observability) |

`start()` listens when asked to and returns the running node. A failed bind releases what it started and throws
`NetworkException`. When listening, call `start()` outside the supplied server's listener and worker
EventLoops. Calling it on one of them throws `IllegalStateException` before binding.

The bootstraps are Netty's, so whatever Netty offers is set there: EventLoops shared with the application's other
servers, epoll or io_uring channels, socket buffers, write water marks. EventLoops the application passes stay
its own: closing the node closes its connections on them, not the EventLoops.

## Wire protocol

Frames are length-prefixed (4 bytes, big-endian, excluding itself). Inside, big-endian, a type byte, then:

| Frame | Layout |
| --- | --- |
| Handshake (0) | version byte, nodeId int, incarnation long, slot unsigned short, slots unsigned short, metadata |
| Heartbeat (1) | nothing |
| Request (2) | requestId int, time left in ms int (0 for none), command int, routeKey long, businessType byte, businessId long, metadata, body |
| Response (3) | requestId int, code int, metadata, body |
| Notify (4) | command int, routeKey long, businessType byte, businessId long, metadata, body |

Metadata is its length as an unsigned short, then its bytes. Handshakes and heartbeats are the node's own and never
reach the handler; `command` is the application's alone, so the whole `int` range is its own. The accepting side
echoes the dialing side's slot and slots. An unknown frame type, a frame longer than this node receives and one
cut short of its fields close the connection. This node speaks protocol version 1.

One codec per connection, after flush consolidation, does the framing both ways: an outgoing message is a header
buffer with the length followed by the body as it is; an incoming body is a slice of what was read.

## Logging

Through `System.Logger`, so any backend can take it; see the workspace README.

| Logger | Logs |
| --- | --- |
| `cn.managame.rpc` | INFO: the node started and closed, a peer dialed or removed, a peer connected (or a new instance of it) and disconnected. DEBUG: each call that timed out, each connection that failed. WARNING: connections closed for silence or a broken protocol, a replaced instance, a callback that threw. ERROR: an authenticator or handler that failed, on a message or on hearing a peer connect or disconnect. |

network's `cn.managame.network` logs the listening socket and each dialed connection underneath.

## Build and test

```bash
mvn -o clean install "-DargLine=-Djdk.net.unixdomain.tmpdir=D:\tmp"
```

Install managame-common and managame-network first. The tests run nodes over real loopback connections with
Netty's leak detection at its strictest, covering:
- answers at once, later from another thread, and after a retain;
- every field reaching the callee, the callback getting its request back, and deadlines;
- failure codes, node and call timeouts, only the first answer counting, and callbacks off the calling thread;
- notifies, broadcasts, and calls and notifies both ways over the connections the dialer opened;
- order by route key over several connections, a key taking another connection while its own is down, and an
  answer coming back on another connection after its request's dropped;
- calls failing at once when the peer's last connection closes, and the answer written meanwhile lost;
- the handler hearing peers on the first connection and the last disconnection, what it kept for a peer
  cleared when that peer leaves; peers grouped by handshake metadata; a lambda that only receives;
- a restart told from a reconnect through a proxy that cuts connections, the old instance's calls failing at once,
  and a newer instance replacing an older one;
- handshakes: two nodes dialing each other, a node answering under another id, protocol versions, a frame before
  the handshake, a frame longer than the largest, a slot beyond the connections, a connection that never shakes
  hands, and the authenticator in both directions;
- heartbeats keeping an idle connection up, a dialer dropping a peer that stops answering, the accepting side
  closing a dialer that goes silent, and answering heartbeats;
- the largest frame; a busy connection; the pending-call limit;
- the handler calling each of two peers as it hears the other connect, while both join, without deadlock, and an
  answer written just before the node closes still reaching its caller;
- removing peers, closing nodes, blocking calls refused on the node's EventLoops and time wheel, callbacks that
  throw and a handler that throws on hearing a peer, and misuse;
- the pending-call table on its own: ids, the limit, failing all, and every call ending exactly once under
  contention.
