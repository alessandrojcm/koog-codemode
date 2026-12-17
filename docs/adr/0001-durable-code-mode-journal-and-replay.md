# Durable code mode: a journal of tool results, recovered by replay

A **program run** executes inside a single Koog node, so Koog's `Persistence` checkpoints never land in the middle of one. If a node crashes 30 calls into a 40-call program, the node runs again from the start and repeats those 30 tool calls, side effects included. We make program runs durable this way: every tool result goes into an append-only **journal** before the program sees it, and recovery re-runs the program deterministically, answering journaled calls from the journal. The journal is the source of truth. Snapshots are not needed for correctness (see ADR 0003), so a recovering node can be on a different psychoscript build.

## Shape

- An installable Koog feature next to `Persistence`: `install(DurableCodeMode) { store = … }`. A user who already has `Persistence` learns one feature and one store.
- The **run id** is Koog's run id. `AIAgentBase.run(input, sessionId)` uses the session id as the run id, so calling `agent.run(input, sessionId)` again after a crash yields the same identity. The run id goes to psychoscript through `ProgramOptions::run_id`.
- One deep **store** interface covers acquiring a run with an **epoch**, appending only while that epoch is current, and reading the journal. Replay, sequencing and recovery live in the library, so the store stays small. It is a public extension point: users implement it for their own storage (DynamoDB, Redis, Postgres, …) without changes to the library. Its contract is written in the interface's KDoc, and a reusable contract test suite checks any adapter against it. The only capability an adapter needs is a conditional write: reject an append whose epoch is no longer current. DynamoDB does this with a `ConditionExpression` and Postgres with `UPDATE … WHERE epoch = ?`. Adapters:
  - in-memory, the default: everything works in a single process with no other infrastructure;
  - shared, for several nodes: any store that supports conditional writes. It holds the journal so another node can read it, and rejects appends that carry an old epoch.

## Correctness

- **Write before delivering.** A tool result is appended before it is released to the VM, so every journaled call has its result on record.
- **Delivery order is recorded.** psychoscript settles host calls in the order they complete, and `Promise.race`/`Promise.any` can observe that order. Each record therefore carries `callId` (program order) and `seq` (delivery order). A sequencer releases results in `seq` order both live and during replay. Every replayed `seq` comes before every live one.
- **Replay ends at the first call with no journal entry.** There is no mode flag: a journaled call returns its recorded result, and any other call runs live and is appended.
- **Nondeterminism is pinned.** `Runtime::random(SeededRandom)` and `Runtime::clock(FixedClock)` are seeded from the run's journal header. Their state is not saved in a snapshot, so replay reinstalls them.
- **Call key as idempotency key.** `<runId>:<callId>` replaces the random `MessagePart.Tool.Call` id in `CodeModeTool`, and tools receive it through `ToolCallMetadata`. Recovery can repeat a call that was in flight at the crash (at-least-once), and only tools that dedupe on this key avoid applying its effect twice.
- **Program hash.** The journal header records a hash of the program text and tool set. Replaying a different program under the same run id fails.

## Consequences

- Replayed calls emit no Koog tool events or spans, because they don't run. Traces of a recovered run have a gap where the replayed calls were.
- `FixedClock` freezes `Date.now`, so programs can't measure elapsed time. The alternative is to record each clock read in the journal.
- Still to prove in a spike: that the sequencer can hold results back without stalling parallel tool calls.

## Considered options

- **Snapshots as the source of truth** (the Temporal-idiomatic design): no replay is needed, but a run can only resume on the build that wrote its snapshot, so rolling deploys strand runs. Snapshotting after every tool result also costs more than a journal row.
- **Program checkpoints in Koog's `PersistenceStorageProvider`**: that interface can't do conditional writes, so it can't fence. A program checkpoint can also hide the latest node checkpoint from `rollbackToLatestCheckpoint`.
