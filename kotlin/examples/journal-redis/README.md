# Redis journal and snapshot stores

An example of extending durable code mode with your own storage: a `JournalStore` and a `SnapshotStore` on Redis,
written against the library's public extension points only. They pass the library's contract suites against a real
Redis in Docker, along with tests for racing nodes, failed scripts and lost connections.

```kotlin
val connection = RedisClient.create("redis://localhost:6379").connect(ByteArrayCodec.INSTANCE)

installDurableCodeMode(
    DurableStorage(
        journal = RedisJournalStore(connection),
        checkpoints = checkpointsEveryNodeCanRead,
        snapshots = RedisSnapshotStore(connection),
    ),
)
```

Both stores take a Lettuce connection with `ByteArrayCodec`, to a standalone server or to the primary through Sentinel
(`MasterReplica.connect`), and never close it. A key prefix (`codemode:` by default) keeps their keys apart from
everything else in the database.

## Depend on it

Through a composite build, as for the library (see the [library's README](../../README.md#depend-on-it)). With
`includeBuild("../koog-codemode/kotlin")` in your settings, add:

```kotlin
dependencies {
    implementation("dev.alessandrojcm:journal-redis:0.1.0") // brings Lettuce
}
```

It needs Redis 7.2 or later: the scripts declare flags in a shebang (7.0), and `RedisDurability.Fsynced` uses
`WAITAOF` (7.2).

### Why Lettuce, and its async API

Lettuce is non-blocking and well maintained. One connection is thread-safe and shared by every coroutine, and Lettuce
supports Sentinel, master-replica and Cluster. Jedis blocks a pooled connection for every call, and Redisson brings a
whole framework. The stores use Lettuce's `CompletionStage` API with `kotlinx.coroutines.future.await`, not its
Kotlin coroutine API. Both are non-blocking, but the coroutine API is still marked `@ExperimentalLettuceCoroutinesApi`
and needs `kotlinx-coroutines-reactive` at run time.

## Keys

Every key of a program run has the run id as a hash tag (`{…}`), so a run's keys share one hash slot, as Redis
Cluster requires of the keys one script touches. In the tag, `%`, `{` and `}` are escaped as `%25`, `%7B` and `%7D`.
The stores take a standalone or master-replica connection. A Cluster variant would take Lettuce's cluster connection
instead; the keys and scripts would carry over unchanged, but it is neither written nor tested here.

| Key | Type | Holds |
| --- | --- | --- |
| `<prefix>{<runId>}:run` | hash | `programHash`, `seed`, `startEpochMs`, `codeModeTool` if the header has one, `epoch`, and `output` once finished |
| `<prefix>{<runId>}:records` | list | the records in append order, each a JSON object |
| `<prefix>{<runId>}:index` | hash | `seq:<seq>` → call id and `call:<callId>` → seq, which make both unique |
| `<prefix>{<runId>}:snapshots` | hash | `delivered:<build>` and `bytes:<build>`, one snapshot per build |

A record reads as `{"seq":0,"callId":2,"tool":"plus","args":"{\"a\":1}","success":"3"}` (or `"failure":"…"`).
The arguments and the result are kept as strings, so they read back byte for byte. Inspect a run with
`redis-cli HGETALL 'codemode:{session-1:call-1}:run'` and `LRANGE 'codemode:{session-1:call-1}:records' 0 -1`.

Nothing expires. Journals stay until you delete them (`RedisJournalStore.delete`, or the library's `DurableRuns`), and a
finished run's snapshots are deleted by the library. `listRunIds` finds runs with `SCAN`, matching the run hashes of the
prefix, so it walks the whole keyspace: use it for operations, not on a hot path. `SCAN` isn't atomic, so a run created
or deleted during it may or may not be listed, as the `JournalStore` contract allows. `deleteFinishedBefore` lists runs that
way, then runs the delete script on each with the cutoff, without reading any records. The store takes a plain
connection, standalone or Sentinel: it doesn't run on Redis Cluster, where `SCAN` would see one node only.

## Fencing and atomicity

Each operation is one Lua script ([`src/main/resources`](src/main/resources/dev/alessandrojcm/codemode/redis)),
which Redis runs atomically, so an epoch check and the write it guards can't be separated:

- `claim.lua` raises the epoch with `HINCRBY`, or sets an explicit one only if it is greater. It writes the header
  for a new run and returns header, epoch, output and records in one reply.
- `record-call.lua` checks the epoch, that the run is unfinished, and that the seq and the call id are new. Only then
  does it write the index and `RPUSH` the record.
- `complete.lua` checks the epoch and that the run is unfinished, then sets `output`.
- `read.lua` (`flags=no-writes`) returns the same view as `claim`, so a read is one consistent snapshot. It also
  runs on a replica.
- `delete.lua` checks that the run has finished, then deletes its hash, records and index.
- `snapshot-put.lua` replaces a build's snapshot only with one that has more delivered results.

Why scripts and not `MULTI`/`WATCH`:

- A Lettuce connection is multiplexed, and `MULTI` and `WATCH` are state of the connection, so concurrent coroutines
  would mix their transactions.
- `WATCH` is optimistic: under contention (32 concurrent claims in the contract suite) it aborts and retries.
- A script takes one round trip and can return the journal it just claimed.

Scripts run by `EVALSHA`, and are sent with `EVAL` only after a `NOSCRIPT` (a restart, a failover, `SCRIPT FLUSH`).
`EVALSHA` fails before running anything, so the fallback never runs a script twice.

Redis does not roll back a script that fails half-way, so every check in a script comes before its first write. That
includes `TYPE` checks on the run's keys, so a key overwritten with another type fails the script before it writes.
The `#!lua` shebang makes a server that is out of memory refuse a writing script before it starts, instead of at its
first write.

Lua numbers are doubles, exact only up to 2^53, and an epoch is a 64-bit integer. So the scripts compare epochs as
decimal strings, and read back the result of `HINCRBY` rather than use its reply.

## Durability

The contract asks for `recordCall` and `complete` to be durable before they return, because the library hands a result
to the program as soon as its `recordCall` returns. Redis replies once the primary has applied a write in memory. What happens
next depends on its configuration:

- With AOF and `appendfsync always`, the write is fsynced before the reply.
- With the default `appendfsync everysec`, a crash can lose up to the last second of writes. With RDB alone, it can lose
  everything since the last snapshot.
- Replication is asynchronous. A failover to a replica that hadn't received a write loses it, epoch raises included.
  Two nodes could then hold the same epoch, which is the one thing fencing must prevent.

`RedisJournalStore(connection, prefix, durability)` can wait after every `claim`, `recordCall`, `complete` and `delete`:

| `durability` | Waits with | Returns once | Cost measured in the tests |
| --- | --- | --- | --- |
| `Applied` (default) | nothing | the primary applied it | one round trip |
| `Fsynced(replicas, timeout)` | `WAITAOF 1 <replicas> <timeout>` | the primary's AOF (and `replicas` replicas' AOFs) fsynced it | about 1 s per write with `everysec`; nothing extra with `always` |
| `Replicated(replicas, timeout)` | `WAIT <replicas> <timeout>` | `replicas` replicas received it | one replication round trip |

A wait that times out short throws `RedisDurabilityException`. The write stands and other clients may already see it.
The library abandons the run, and a recovery replays the record, as for any write whose reply was lost. `WAIT` and
`WAITAOF` block the connection until they return, holding up every command queued behind them, so give a store that
waits a connection of its own.

Even with these waits, Redis is not a consensus store. `WAIT` makes losing a write across a failover unlikely, not
impossible: Sentinel can still promote a replica that missed it. What to choose:

- Losing a journal record is tolerable (the call runs again, and idempotent tools dedupe on the call key): `Applied`
  on a server with `appendfsync always` is enough on one node.
- A failover must not lose an epoch: use `Replicated`, or `Fsynced(replicas = 1, …)`, with `min-replicas-to-write`.
- Strict durability across node failures: use a store with synchronous replication, such as the JDBC store on
  PostgreSQL with synchronous standbys.

Run Redis with `maxmemory-policy noeviction` (the default). An evicted run loses its records and resets its epoch, so a
stale owner could write again.

## Demo

`src/demo` is a runnable agent with a mock LLM, so it needs no API key. Its program makes four calls and snapshots
after each result. The node "dies" in the third call, and `LocalSupervisor` runs the session again. The second
attempt restores the agent graph from its `Persistence` checkpoint and resumes the program from the snapshot in Redis.
It then runs only the call that was in flight and the last one.

```sh
mise run redis:demo   # starts Redis from docker-compose.yml on port 16379, then runs the demo
docker compose -f examples/journal-redis/docker-compose.yml down -v
```

Without mise, start any Redis and run `REDIS_URL=redis://localhost:6379 ./gradlew :examples:journal-redis:demo`.

## Tests

`mise run check` runs them against Redis 8.4 in Docker through Testcontainers, one container per test class. With no
Docker, or a Docker that runs Windows containers, they skip. On Colima, OrbStack or Rancher Desktop, the build points
Testcontainers at the Docker CLI's current context when `DOCKER_HOST` is unset.

- `RedisJournalStoreContractTest`, `RedisSnapshotStoreContractTest`: the library's contract suites, including that a
  caller with no dispatcher never resumes on Lettuce's event loop.
- `RedisJournalStoreNodesTest`: the library's `JournalStoreNodesContract`. Two nodes with their own clients race
  `claim`, `recordCall`, `complete` and `delete` over 40 runs, with null and explicit epochs. Each round leaves exactly one owner,
  and every append that returned is in the journal. A stale owner's writes all land before the takeover or not at all,
  reads during appends are consistent snapshots, and the stored keys always agree with each other.
- `RedisJournalStoreTest`:
  - Epochs above 2^53 stay exact, and `Long.MAX_VALUE` can't overflow.
  - Run ids with braces get keys of their own, and text and bytes round-trip exactly.
  - Script failures write nothing: out of memory (`maxmemory 1`), a key of the wrong type, and scripts flushed from
    the cache.
  - The durability waits: `Fsynced` on AOF, and `Replicated` with no replica, which fails while the write stays.
- `RedisConnectionFailureTest` (Redis behind Toxiproxy):
  - A reply delayed past the command timeout: the append ran once, and the next owner replays it.
  - A connection dropped after the script ran: Lettuce re-sends the append, which is rejected as a duplicate seq, and
    the record is there once.
  - A connection killed while `CLIENT PAUSE WRITE` holds the append before it runs: re-sent once reconnected, or, with
    `autoReconnect` off, failed with nothing written.
- `RedisReplicationTest`: with a real replica, `Replicated` and `Fsynced(replicas = 1)` writes are on the replica
  when they return.
- `RedisDurableAgentTest`: the demo's wiring. A crashed session resumes from its snapshot and journal in Redis, and a
  new process, with new connections and stores, resumes a session an earlier one left half-done.

## Writing your own adapter

What this one taught:

- **Make the conditional write one atomic step.** The epoch check and the write it guards must not be separable:
  one script, one transaction with a row lock, or one conditional put. With a check-then-write over two round trips,
  a stale owner can write after a takeover.
- **Return the journal from `claim` in the same step.** An append that lands between the epoch raise and a separate
  read would be in the journal but missing from what the new owner replays.
- **Put every check before the first write** if the store doesn't roll back a failed step, as Redis scripts don't.
- **Expect your client to retry.** Lettuce re-sends in-flight commands after a reconnect. An append whose first send
  landed then fails as a duplicate. That is safe, because the record is there once, but it is a failure the caller
  sees. Treat any failed write as "may have happened". The contract allows it, and the tests should prove the journal
  stays consistent either way.
- **Keep 64-bit numbers exact** through every layer: Lua and JSON numbers are doubles.
- **Don't run callers on the client's I/O thread.** A Lettuce future completes on its event loop, and `await` from a
  coroutine with no dispatcher resumes right there. The stores switch back to `Dispatchers.Default`.
- **Run the contract suites, then test what they can't check:** several connections or processes racing, a write that
  fails before or after it lands, and your store's own failure modes.
- **Be honest about durability.** The contract's "durable before returning" is the store's to deliver. Say what
  configuration delivers it.
