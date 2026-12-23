# Durable code mode on PostgreSQL, across two processes

The billing agent of [journal-memory](../journal-memory), run as two nodes, which are separate JVMs sharing one
PostgreSQL database. Node A starts a session and dies (`exitProcess`) in its fourth charge, after charging the customer
and before the program gets the receipt. Node B, started afterwards with the same session id and a fresh
`LocalSupervisor`, recovers the session from what A left in the database. See
[Durable code mode](../../README.md#durable-code-mode) in the library's README for the guarantees and the wiring, and
[`jdbc`](../../jdbc/README.md) for the stores' tables and assumptions.

Each node keeps all of its state in that database:

| What | Store | Tables |
| --- | --- | --- |
| program-run journals | `JdbcJournalStore` | `codemode_runs`, `codemode_records` |
| program-run snapshots | `JdbcSnapshotStore` | `codemode_snapshots` |
| agent checkpoints | Koog's `PostgresPersistenceStorageProvider` (module `ai.koog:agents-features-sql`) | `agent_checkpoints` |
| the example's charges | `Ledger` | `example_charges` |

`SharedStorage.open` creates them all on start (`JdbcSchema.create`, the provider's `migrate()`). Both nodes run the
mock LLM, so the example needs no network.

## Run it

```sh
mise run journal-postgres:up       # PostgreSQL 18 in Docker, on localhost:55432
mise run journal-postgres:node A   # dies in its fourth charge
mise run journal-postgres:node B   # recovers the session
mise run journal-postgres:down     # stops PostgreSQL and deletes its data
```

Both nodes take an optional session id (`mise run journal-postgres:node A my-session`); it defaults to
`invoices-2026-12`. Without mise, run `./gradlew :examples:journal-postgres:run --args="A"`, adding
`--jdbc-url=jdbc:postgresql://host:port/db?user=…&password=…` for another database.

Node A:

```text
Node A, session invoices-2026-12
  journal of invoices-2026-12:call-1: none
  ledger: 0 charges
  charge ada 1200 -> rcpt-1 (charged; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:0)
  charge grace 800 -> rcpt-2 (charged; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:1)
  charge alan 1500 -> rcpt-3 (charged; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:2)
  charge edsger 300 -> rcpt-4 (charged; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:3)
  snapshot stored after 2 results
  node A dies (exit 137) before the program gets rcpt-4
```

Node B:

```text
Node B, session invoices-2026-12
  journal of invoices-2026-12:call-1: epoch 1, 3 records, unfinished
  ledger: 4 charges
  charge edsger 300 -> rcpt-4 (already charged by node A, same receipt; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:3)
  charge barbara 950 -> rcpt-5 (charged; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:4)
  program run invoices-2026-12:call-1, epoch 2: resumed from the snapshot after 2 results; replayed 1 from the journal, ran 2 live
< Charged 5 invoices: rcpt-1, rcpt-2, rcpt-3, rcpt-4, rcpt-5.
LLM calls on node B: 1
Ledger:
  rcpt-1: ada 1200, charged by node A (key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:0)
  ...
  rcpt-5: barbara 950, charged by node B (key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:4)
```

B restores the agent graph from A's last checkpoint, so it never asks the LLM for the program. It claims the
journal at epoch 2, resumes the program from A's snapshot, takes alan's receipt from the journal, and runs edsger's
call again with the same call key, which the ledger answers with A's charge. Node A waits for its snapshot to be stored
before dying so that the run shows a resume from it. The snapshot may cover three results instead of two, and then
nothing is replayed from the journal.

Running a node again on a finished session does nothing new: the session's checkpoints are closed, and the program
run's journal returns its recorded output, because the mock LLM always names its `run_code` call `call-1`. Use another
session id, or `journal-postgres:down`, to start over.

## What this doesn't do

- Nothing notices that A died: you start B. `LocalSupervisor` only retries an attempt that throws inside its own
  process. For automatic failover between nodes, use `TemporalSupervisor`, as [durable](../durable) does.
- Don't run two nodes on one session at once with `LocalSupervisor`. Each takes the journal's next epoch, so the later
  one fences the earlier out, but nothing stops the earlier one from taking the journal back on its next attempt.

## Test

`TwoNodeRecoveryTest` does the same with two JVMs running the example's main against PostgreSQL 18 from Testcontainers,
then checks the ledger, the journal and B's output. It skips without Docker. It runs one container: the build turns
off Testcontainers' Ryuk reaper and start-up checks, and the test stops the container itself. Testcontainers doesn't
read Docker contexts, so when `DOCKER_HOST` is unset the build passes it the current context's endpoint (for Colima,
OrbStack and the like).
