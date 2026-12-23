# tear tests

Property and model tests run with [tear](https://github.com/anomalyco/tear) 0.4.0, which hunts for interleavings and
action sequences that break an invariant, shrinks a failure to a few steps, and prints a token that replays it. They
sit outside `mise run check`, which never needs tear.

| Directory       | What it tests                                                                                   | Run                         |
|-----------------|-------------------------------------------------------------------------------------------------|-----------------------------|
| `rust/`         | the native library ([`rust/`](../rust) at the repository's root): the turn gate's delivery order, durable replay, stall detection, recovery from snapshots, aborts, refused calls | `mise run tear:rust [runs]` |
| `journal-host/` | the `JournalStore` contract, against any store, with nodes racing for the same runs              | `mise run tear:journal [store] [runs]` |

## `rust/`: property tests of the native library

A crate of its own (it has its own workspace and lockfile), because cargo fetches a git dependency (`tear-pbt`) even
when it's optional or only a dev-dependency; in the library's crate that would mean every build of the library fetching
tear. It reaches the library's internals through that crate's `testing` feature.

`mise run tear:rust` runs every property with `PBT_MAX_RUNS` cases (1000 by default), in both of psychoscript's
snapshot modes (`PSYCHOSCRIPT_ROUNDTRIP=0` and `1`). A failure prints a replay command; add `--release`, as the task
builds in release mode.

## `journal-host/`: the `JournalStore` model test

A tear host, built with tear's Kotlin host helper. tear doesn't publish the helper, so `mise run tear:fetch`, which
`tear:journal` runs first, downloads tear 0.4.0's source archive, checks its SHA-256 and unpacks `hosts/kotlin` into
`tear/build/`.

Three nodes claim, record calls in, complete and read two runs' journals, each through a store of its own (its own
connection pool, for JDBC), in rounds of up to three actions at once. After every round the test checks the replies and
the journals against what earlier rounds established: one owner per epoch, epochs rise, a fenced or finished owner can't
write, journals hold exactly the acknowledged appends in contiguous `seq` order, the first header and the recorded
program result stick, reads are prefixes that include every earlier append, and `listRunIds` lists exactly the runs that
have a journal. Deleting runs isn't modelled, since the model's facts assume each run has one journal for the whole
trial: the contract suites (`JournalStoreContract`, `JournalStoreNodesContract`) cover `delete` and
`deleteFinishedBefore`, including deletes racing `claim`, `recordCall` and `complete`.

```sh
mise run tear:journal                      # in-memory store, gated mode, 200 trials, --schedule random
mise run tear:journal jdbc 1000            # JdbcJournalStore on an embedded PostgreSQL (no Docker)
mise run tear:journal jdbc 1000 --schedule pct
mise run tear:journal jdbc 300 --mode parallel
```

`--mode` decides how a round's actions run:

- `gated` (the default): each on a thread of its own, stopping before every SQL statement and commit, which tear's
  scheduler picks the order of (`--schedule random` or `pct`). It finds races, and its tokens replay them.
- `serial`: one after another, in the order tear drew them. It replays exactly but finds no races.
- `parallel`: on free threads, as the JVM schedules them. It finds races, but its tokens may not replay them.

A failure prints a `tear test --host … --replay <token>` command; add `--twice` to check that it reproduces.

On macOS, tear's sandbox keeps PostgreSQL from deleting its System V shared memory segment when it stops, and macOS
allows only 32 segments (`sysctl kern.sysv.shmmni`). `tear:journal` deletes the segments its run left behind, but a
`tear test` you run yourself with the JDBC store leaves one each time. Once they run out, embedded PostgreSQL fails at
`initdb`; list them with `ipcs -mop` and delete those with no attachments (`NATTCH` 0) with `ipcrm -m <id>`.

### Testing another store

The host finds stores by name through `java.util.ServiceLoader`. To test another `JournalStore`, such as the Redis store
in `kotlin/examples/journal-redis`:

1. Implement `JournalStoreFactory` (in `journal-host/src/main/kotlin/…/JournalStoreFactory.kt`) with a public
   no-argument constructor:
   - `name` is what `tear:journal` selects it by, such as `redis`.
   - `open(nodes, interleaving)` returns one store per node, as separate processes would have (each with its own
     client), plus one to observe the journals with, all over journals no other trial sees: give each trial a fresh key
     prefix, and delete its keys in `TrialStores`' `onClose`.
   - `close()` stops what the factory started once per host process.
   - For `gated` mode, report each step of a call to `interleaving.point(label)`: for Redis, before each script runs
     (each script is atomic, so that is the only place calls can interleave). A store whose calls can wait on a lock
     another call holds also passes `interleaving.waitsWhen { … }` a check for that wait; see `gated` in
     `GatedJdbc.kt`. A factory that ignores `interleaving` is still tested; each call then counts as one step.
2. List the class in `journal-host/src/main/resources/META-INF/services/dev.alessandrojcm.codemode.tear.journal.JournalStoreFactory`,
   or in that file in your own module's resources.
3. Put the store on the host's classpath: add its module to `journal-host/build.gradle.kts`'s dependencies as the
   included build (`includeBuild("../../kotlin")` in `journal-host/settings.gradle.kts`) exposes it, `group:name:version`, as
   for `koog-codemode-jdbc`.
4. Run `mise run tear:journal redis`.

A store that needs a server should start it in the factory if it can (as the JDBC factory starts PostgreSQL), and
otherwise read its address from the environment and fail `open` with a message saying what to start.

Planted bugs are a quick way to check that the test catches a store's mistakes: make the store accept a stale epoch
for a moment (in Redis, skip `record-call.lua`'s `current ~= epoch` check) and a run should fail with
`no-write-after-fence` within a few trials.
