# Code mode

Code mode lets a Koog agent's LLM write one JavaScript program that calls the agent's tools, run in psychoscript instead of one model round-trip per tool call.

## Language

**Program run**:
One execution of an LLM-written program, inside a single code-mode node, identified by a **run id**.
_Avoid_: execution, job

**Program result**:
How a **program run** ended, as `run_code`'s result: its value as JSON, or its error's kind and message and its **completed calls**, with what it logged. A program that failed is a failed tool call.
_Avoid_: output (for the result itself), outcome

**Completed call**:
A tool call of a **program run** whose tool returned before the run ended, with its arguments and result or error; a failed **program result** lists them, since their effects took place. For a durable run, its **journal**'s records.
_Avoid_: partial result

**Run id**:
The identity of one **program run**, unique per `run_code` call: `<sessionId>:<run_code tool-call id>`.
_Avoid_: execution id, workflow id, session id

**Call key**:
`<runId>:<callId>`, the stable identity of one tool call within a **program run**; also its idempotency key.
_Avoid_: tool call id, request id

**Journal**:
The append-only record of a **program run**'s delivered tool results, in **delivery order**; the run's source of truth.
_Avoid_: log, history, event store

**Delivery order**:
The order in which tool results were released to the program, recorded as `seq`; distinct from call order (`callId`).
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
One run of a supervised session by the **supervisor**, numbered from 1, carrying the **epoch** its **program runs** acquire their journals with, or none for each journal's next epoch.
_Avoid_: retry, try

**Abandoned run**:
A **program run** an operator ended without finishing it: fenced out at a new **epoch** and recorded as failed with kind `Abandoned`, so its **replay** returns that failure instead of running the program.
_Avoid_: cancelled run, killed run

**Snapshot**:
Saved VM bytes for a **program run**, valid only on the build that wrote them; used only to shorten **replay**.
_Avoid_: checkpoint (that is Koog's per-node state)
