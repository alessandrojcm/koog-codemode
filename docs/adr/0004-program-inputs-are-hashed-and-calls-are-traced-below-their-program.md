# Program inputs are hashed, and a program's calls are traced below it

> `JournalHeader.codeModeTool` and `ProgramCall.callId` have since been renamed `codeModeToolName` and `callIndex`.

Two gaps showed up once programs did real work. A program's only inputs were its source text and its tool results, so
the LLM had to copy a document into the program to work on it (issue #17). And a program's tool calls were siblings
of the code-mode call in Koog's events and spans, tied to it only by a run id that was random outside durable mode
(issue #18).

## Inputs

- **Shape.** A `CodeModeTool` takes `ProgramInput`s: a name, a description, and a function from the agent's context to
  a value, which is encoded as JSON with the value's serializer. The function runs at each call of the tool, so one
  input serves a constant, the agent's input, or an earlier result a node put in the agent's storage. A static
  `Map<String, JsonElement>` would cover only constants, and a per-run setter on the tool would race between parallel
  code-mode calls and wouldn't survive a `Persistence` restore.
- **One global.** The values reach the program as psychoscript bindings, through `ProgramOptions::bindings`: the Rust
  crate binds each entry of a JSON object it is given, and the Kotlin side gives it one, `inputs`. One read-only global
  keeps inputs out of the program's own names, as `tools` does for tools; a program without inputs has no `inputs`.
- **Description.** The description lists `inputs.<name>: <type> // <description>`, the type rendered from the
  serializer as results are. Sizes aren't listed: the description is a tool descriptor, fixed when the tool is built,
  while the values are computed per call.
- **Durable runs hash them.** The inputs join the program text and tool schemas in the program hash, and are not
  journaled. A recovery must therefore compute the same values, which an input taken from the agent's input or a
  checkpointed node's output does; one that changes between attempts fails the recovery with
  `ProgramMismatchException` instead of silently replaying a journal written for other data. Journaling them would let a
  recovery run on values it no longer has, but would put a possibly large document in every journal header and leave
  the hash unable to tell two runs apart. A program without inputs hashes as before, so existing journals still match.
- **Snapshots carry them.** psychoscript keeps bindings in the VM's state, so a run resumed from a snapshot reads the
  values it was saved with; the hash has already checked they are the same. Large inputs make snapshots larger.

## Tracing

- **Koog gives a tool nothing about its own call.** `ToolBase.execute` receives arguments and metadata; the tool-call
  id and the event id are only in the events. A feature's `provideToolCallMetadata` sees them, so `CodeModeTracing`
  (and `DurableCodeMode`, which needs the tool-call id anyway) hands each code-mode call its tool-call id, event id and
  execution path in its metadata. Without either feature nothing changes but the call key's format.
- **Nesting spans.** Koog's OpenTelemetry feature picks a tool span's parent by the event's execution path: it walks up
  `executionInfo` to the nearest span it holds. A program's calls go through a `ContextualAgentEnvironment` over the
  agent's environment, bound to a context whose path is the code-mode call's with its event id appended, which is the
  path of the code-mode call's own span. So each call's span is a child of `execute_tool run_code`, and an event
  handler reads the link from `executionInfo.partName`. The context delegates everything else to the agent's, so state,
  storage and the LLM session stay shared, and is never assigned to, so parallel code-mode calls don't race on Koog's
  mutable `executionInfo`.
- **The unbound environment.** Koog binds the agent's environment to a context and keeps the unbound one private. The
  feature captures it in `interceptEnvironmentCreated`, as the features installed before it left it.
- **Run ids.** With the tool-call id known, a run outside durable mode takes `DurableRuns.runId(sessionId, toolCallId)`
  as a durable run does, and every call key starts with it. Call keys are `<runId>:<generation>:<callId>` in both
  modes; outside durable mode each execution draws its generation, so a provider that reuses tool-call ids can't make a
  key repeat.
- **Metadata.** Each call's metadata holds a `ProgramCall` (code-mode tool, its tool-call id, run id, call key, call
  id) under `CodeModeTool.PROGRAM_CALL`, next to the call key. The journal header records the code-mode tool's name in
  `JournalHeader.codeModeTool`, which the JDBC and Redis stores keep; the JDBC schema adds its column to an existing
  runs table.

## Consequences

- An agent that wants nested spans installs `CodeModeTracing` (or `DurableCodeMode`).
- Programs' calls would skip an environment that a feature installed after `CodeModeTracing` replaces, so an agent
  run where a feature installed after it intercepts the environment's creation fails as it starts, with a
  `CodeModeSetupException`. Koog doesn't publish the install order; the check reads it from Koog's pipeline by
  reflection.
- Replayed calls still emit no events or spans; `ProgramRunReport` remains how a recovery is observed.
