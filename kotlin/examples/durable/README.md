# Durable code mode, end to end

An agent that does arithmetic in code mode and survives its node dying mid-program. It puts every durable piece
together:

- `SummingAgent`: a code-mode agent with Koog's `Persistence` (checkpoints as files every node can reach) and
  `DurableCodeMode`, keeping journals and snapshots in PostgreSQL (`JdbcJournalStore`, `JdbcSnapshotStore`). Its
  `supervised` agent is what each node registers with Temporal.
- `Adder`: the `add` tool, which reads each call's call key, as a tool with an effect would to apply it once.

`FailoverTest` runs a session with `TemporalSupervisor` on two worker nodes, in Temporal's in-process test server, on
an embedded PostgreSQL, with a mock LLM: no Docker and no network. The program makes eight dependent `add` calls and
snapshots every two results. Worker A stops heartbeating in the sixth call, after its snapshot at four results is
stored. Temporal gives worker B attempt 2 (epoch 2), which:

- restores the agent graph from A's checkpoint, so it never asks the LLM for the program again;
- resumes the program from the snapshot, so the first four calls aren't made again;
- replays the fifth call from the journal, and runs the sixth (A's call in flight, with the same call key) and the
  rest live.

When A's call in flight finally returns, its result is fenced out and the journal is left unchanged.

Run it with `mise x -- gradle :examples:durable:test`, or `./gradlew :examples:durable:test` without mise.
