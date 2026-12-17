# Durable code mode: a journal of tool results, recovered by replay

A **program run** executes inside a single Koog node, so Koog's `Persistence` checkpoints never land in the middle of one. If a node crashes 30 calls into a 40-call program, the node runs again from the start and repeats those 30 tool calls, side effects included. We make program runs durable this way: every tool result goes into an append-only **journal** before the program sees it, and recovery re-runs the program deterministically, answering journaled calls from the journal. The journal is the source of truth. Snapshots are not needed for correctness (see ADR 0003), so a recovering node can be on a different psychoscript build.

## Shape

- A program run is durable when a `DurableProgramRun(store, runId, epoch?)` is in the coroutine context of `CodeModeTool`; without one, code mode behaves as before. An installable Koog feature next to `Persistence` (`install(DurableCodeMode) { store = … }`) will put it there.
- Each program run needs its own **run id**. One agent run can call `run_code` several times, even in parallel, so the agent's run id (the session id, in `AIAgentBase.run`) is not enough on its own. The planned id is `<sessionId>:<run_code tool-call id>`. It stays stable across a crash as long as `Persistence` restores the LLM response holding that tool call. The run id goes to psychoscript through `ProgramOptions::run_id`.
- One deep **store** interface, `JournalStore`, has four operations: `acquire` (create the run, or take it over at a higher **epoch**), `append` (only while that epoch is current), `finish` (record the output) and `read`. Replay, sequencing and recovery live in the library, so the store stays small. It is a public extension point: users implement it for their own storage (DynamoDB, Redis, Postgres, …) without changes to the library. Its contract is written in the interface's KDoc, and `JournalStoreContract` in the `testFixtures` source set checks any adapter against it. The only capability an adapter needs is a conditional write: reject an append whose epoch is no longer current. DynamoDB does this with `TransactWriteItems`, combining a condition check on the run item with a put of the record; Postgres does it with `UPDATE … WHERE epoch = ?`. Adapters:
  - `InMemoryJournalStore`, the default: everything works in a single process with no other infrastructure;
  - shared, for several nodes: any store that supports conditional writes. It holds the journal so another node can read it, and rejects appends that carry an old epoch.

## Correctness

- **Write before delivering.** A tool result is appended before it is released to the VM, so every journaled call has its result on record.
- **Replay is per call.** A call whose key is in the journal gets its recorded result; any other call runs live and is appended. There is no mode flag and no single point where replay ends. The call that was in flight at the crash can be unjournaled while later calls are journaled, so replayed and live calls interleave.
- **Delivery order is recorded and enforced in Rust.** psychoscript hands results to the program in the order their futures wake, and `Promise.race`/`Promise.any` can observe that order. Each record therefore carries `callId` (program order) and `seq` (delivery order). Kotlin assigns `seq` as it appends. In the Rust crate, each tool future waits for its turn as its last step: the poll that finishes result `n` passes the turn to `n + 1` and wakes it. Result `n + 1` therefore enters psychoscript's inbox after result `n` even when both are ready in the same poll. Releasing results in order from Kotlin alone is not enough, because the completions wake from different threads.
- **Nondeterminism is pinned.** `Runtime::random(SeededRandom)` and `Runtime::clock(FixedClock)` are seeded from the run's journal header. Their state is not saved in a snapshot, so replay reinstalls them.
- **Call key as idempotency key.** `<runId>:<callId>` is the `MessagePart.Tool.Call` id, and tools also receive it in `ToolCallMetadata` under `CodeModeTool.CALL_KEY`. Recovery can repeat a call that was in flight at the crash (at-least-once), and only tools that dedupe on this key avoid applying its effect twice. Only `ToolBase` tools can read the metadata; `Tool` subclasses and `@Tool` methods can't.
- **Program hash.** The journal header records a hash of the program text and the names of the tools it may call. Replaying a different program under the same run id fails with `ProgramMismatchException` and leaves the epoch unchanged, so the rightful owner isn't fenced out.
- **Failures stop the run.** A tool's own failure is a journaled result like any other. Anything else stops the run: losing ownership (`FencedOutException`), a store error, a replayed call whose tool or arguments differ from the journal (`ReplayDivergedException`), or an exception from the environment itself. The VM is aborted, `CodeModeTool.execute` throws, and no later call runs live.
- **A finished run is not re-run.** Its recorded output is returned.

## Consequences

- Replayed calls emit no Koog tool events or spans, because they don't run. Traces of a recovered run have a gap where the replayed calls were.
- `FixedClock` freezes `Date.now` and `console.time` for the whole run, so programs can't measure elapsed time. The alternative is to record each clock read in the journal.
- Appends are serialized, so delivering N results costs about N round-trips to the store. Tools still run in parallel. Group commit is the fix if a remote store makes this slow.
- The ordering argument rests on psychoscript internals, not a documented guarantee. Results enter the inbox in wake order, the inbox is first-in-first-out, and microtasks drain before each inbox entry. Grouping results into one poll or several only changes when newly queued calls launch, and call ids are assigned when a call is made (`host.rs`), not when it launches. A psychoscript upgrade could change any of this; the race tests are the tripwire.
- A replay that diverges in a way the tool-and-arguments check misses waits for a turn that never comes, and hangs instead of failing. The supervisor should treat a stalled replay as a divergence.
- The program hash covers tool names, not tool schemas or versions.
- The library reads the journal before `acquire` to check the program hash, which leaves a small race between the two. An explicit epoch passed to `acquire` must be greater than the current one.

## Considered options

- **Snapshots as the source of truth** (the Temporal-idiomatic design): no replay is needed, but a run can only resume on the build that wrote its snapshot, so rolling deploys strand runs. Snapshotting after every tool result also costs more than a journal row.
- **Program checkpoints in Koog's `PersistenceStorageProvider`**: that interface can't do conditional writes, so it can't fence. A program checkpoint can also hide the latest node checkpoint from `rollbackToLatestCheckpoint`.
- **The agent's run id as the run id**: one agent run can hold several program runs, which would then share a journal.
- **A Kotlin-side sequencer**: releasing results in `seq` order from Kotlin left the order the program saw up to thread scheduling. With the Rust turn disabled, both race tests failed on every run.
