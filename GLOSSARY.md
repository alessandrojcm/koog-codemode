# Code mode

Code mode lets an agent's LLM write one JavaScript program that calls the agent's tools, run in psychoscript instead of one model round-trip per tool call. Names in backticks are the Kotlin implementation's; `elixir/README.md` maps them to Elixir's.

## Language

**Program run**:
One execution of an LLM-written program, inside a single code-mode node, identified by a **run id**.
_Avoid_: execution, job

**Program result**:
How a **program run** ended, as `run_code`'s result: its value as JSON, or its error's kind and message and its **completed calls**, with what it logged. A program that failed is a failed tool call.
_Avoid_: output (for the result itself), outcome

**Completed call**:
A tool call of a **program run** whose tool returned before the run ended, with its arguments and result or error; a failed **program result** lists them, since their effects took place. For a durable run, its **journal**'s recorded calls.
_Avoid_: partial result

**Run id**:
The identity of one **program run**, unique per call of a code-mode tool (`run_code` or another name): the session id, with `\` and `:` escaped, then `:` and that call's tool-call id (`DurableRuns.runId`). Random when the tool-call id is unknown: no tool-call id from the LLM, or neither `CodeModeTracing` nor `DurableCodeMode` installed to tell it.
_Avoid_: execution id, workflow id, session id

**Program input**:
A named value a code-mode tool computes from the agent's context for each **program run**, which the program reads as `inputs.<name>` instead of the LLM writing it into the program (`ProgramInput`). Part of the program hash of a durable run.
_Avoid_: binding (psychoscript's mechanism underneath), argument, parameter

**Program call**:
Where one tool call of a **program run** came from, as the tool reads it from its metadata: the code-mode tool and its call's tool-call id, the **run id**, the **call key** and the call index (`ProgramCall`).
_Avoid_: parent call, origin

**Generation**:
Which of the **journals** a **run id** has had: drawn at random when the journal is created, so a run deleted and run again gets a new one. Outside durable mode, drawn for each execution.
_Avoid_: version, incarnation

**Call key**:
`<runId>:<generation>:<callIndex>`, the identity of one tool call of a **program run**, and its tool-call id in Koog's events; stable across attempts only in a durable run, where it is also the idempotency key an **idempotency store** dedupes on.
_Avoid_: tool call id, request id

**Idempotency store**:
Where a tool with side effects records each call's result by **call key**, so that a call made again on recovery gets the first result instead of repeating the effect (`IdempotencyStore`).
_Avoid_: call-key ledger, effect log

**Journal**:
The append-only record of a **program run**'s delivered tool results, in **delivery order**; the run's source of truth.
_Avoid_: log, history, event store

**Delivery order**:
The order in which tool results were released to the program, recorded as each call's `deliveryIndex`; distinct from call order (`callIndex`).
_Avoid_: completion order

**Replay**:
Re-running a **program run** from its source, answering journaled calls from the **journal** and running the rest live.
_Avoid_: re-execution, retry

**Epoch**:
A counter that identifies the current owner of a **program run**; the **journal** rejects appends carrying an older one.
_Avoid_: fencing token, lease id, generation

**Supervisor**:
Whatever notices that a node died and runs the agent again with the same **run id**.
_Avoid_: watcher, orchestrator

**Attempt**:
One run of a supervised session by the **supervisor**, numbered from 1, carrying the **epoch** its **program runs** claim their journals with, or none for each journal's next epoch.
_Avoid_: retry, try

**Abandoned run**:
A **program run** an operator ended without finishing it: fenced out at a new **epoch** and recorded as failed with kind `ProgramFailureKind.ABANDONED`, so its **replay** returns that failure instead of running the program.
_Avoid_: cancelled run, killed run

**Snapshot**:
Saved VM bytes for a **program run**, valid only on the build that wrote them; used only to shorten **replay**.
_Avoid_: checkpoint (that is Koog's per-node state)
