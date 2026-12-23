# Durable code mode in memory

A billing agent whose program charges five customers, and whose agent run crashes in the fourth charge after the
customer has been charged but before the program gets the receipt. Everything lives in one process: `Persistence` on
`InMemoryPersistenceStorageProvider`, and `DurableCodeMode` on `InMemoryJournalStore` and `InMemorySnapshotStore`, with
`LocalSupervisor` retrying the session. See [Durable code mode](../../README.md#durable-code-mode) in the library's README
for what the journal guarantees and how to wire it.

- `BillingAgent`: the code-mode agent with both features installed, and the `SupervisedAgent` the supervisor runs. Each
  attempt builds a fresh agent instance on the same `InMemoryDurability` stores.
- `ChargeTool` and `Ledger`: the `charge` tool passes each call's call key (`CodeModeTool.callKeyOf`) to the ledger as
  its idempotency key, as you would to a payment provider.
- `BillingMode`: durable code mode, or plain tool calling for the comparison (see [Without code mode](#without-code-mode)).
- `Scenario.kt`: the invoices, the mock LLM's program, and the crash, an `Error` thrown from the tool (Koog turns a
  tool's `Exception` into a result for the LLM instead of failing the run).

## Run it

```sh
mise run journal-memory          # mock LLM, no network
mise run journal-memory --live   # OpenCode Go (hy4-flash), key from the keychain through fnox
```

With the mock LLM it prints:

```text
  attempt 1: charge ada 1200 -> rcpt-1 (charged; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:0)
  attempt 1: charge grace 800 -> rcpt-2 (charged; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:1)
  attempt 1: charge alan 1500 -> rcpt-3 (charged; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:2)
  attempt 1: charge edsger 300 -> rcpt-4 (charged; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:3)
  program run invoices-2026-12:call-1, epoch 1: replayed 0 from the journal, ran 3 live; stopped: SimulatedCrash: ...
  attempt 2: charge edsger 300 -> rcpt-4 (already charged, same receipt; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:3)
  attempt 2: charge barbara 950 -> rcpt-5 (charged; key invoices-2026-12:call-1:7c1e0a9b42d5f8e3:4)
  program run invoices-2026-12:call-1, epoch 2: resumed from the snapshot after 2 results; replayed 1 from the journal, ran 2 live
< Charged 5 invoices: rcpt-1, rcpt-2, rcpt-3, rcpt-4, rcpt-5.
LLM calls: 2
```

Attempt 2 restores the graph from the checkpoint, so the LLM isn't asked for the program again. It resumes the
program from the snapshot, gets alan's receipt from the journal, and runs edsger's call again with the same call key, so
the ledger returns the first receipt. The snapshot sometimes covers three results instead of two; then nothing is
replayed from the journal, with the same outcome. The crash waits for that snapshot to be stored, so that the run shows
a resume from it; a real crash doesn't wait, and the recovery then replays more of the journal.

`BillingAgentTest` checks both runs below with the mock LLM.

## Without code mode

`BillingMode.TOOL_CALLING` bills the same invoices as a plain Koog agent: the LLM calls `charge` itself, once per
invoice, with no journal and no checkpoint. A plain tool call carries no call key, so `ChargeTool(keyed = false)` gives
each one a key of its own (a keyed `ChargeTool`, the default, refuses a call without one). The same crash and the same
`LocalSupervisor` then start the conversation over, and the ledger charges the first four customers a second time.

```sh
mise run journal-memory --tool-calling   # mock LLM
mise run journal-memory:compare          # both modes against OpenCode Go
```

The comparison audits the ledger after each run (`LedgerAudit`): a run is correct only if every invoice was charged
exactly once, and the answer names anyone charged twice.

## What in-memory durability buys you

- **A crashed agent run, yes.** When the agent run throws (a tool's `Error`, a failed LLM call, a bug in a node),
  `LocalSupervisor` runs the session again in the same process, and the new attempt resumes the program without
  repeating the calls it had finished.
- **A crashed process, no.** The journals, snapshots and checkpoints die with the process. A new process asks the LLM
  again and runs every call live. A tool with an effect then repeats it, unless it dedupes on a key that is stable
  across processes. The call key isn't: it contains the `run_code` call's id, which a real LLM gives anew, and the
  generation of the run's journal, which a new journal draws at random. So even with the mock LLM, which always gives
  `call-1`, the new process charges the customers again, as the test shows. To survive a process crash, use stores
  that outlive it, as [journal-postgres](../journal-postgres) does.
- `LocalSupervisor` notices exceptions only: an agent run that hangs is never retried.
- The in-memory stores keep every finished journal and checkpoint until the process ends.
