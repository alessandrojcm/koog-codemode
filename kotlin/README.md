# koog-codemode

Code mode for [Koog](https://github.com/JetBrains/koog) agents. Instead of making one tool call per step, the LLM
writes a single JavaScript program that calls your tools. The program runs in
[psychoscript](https://crates.io/crates/psychoscript), a confined interpreter with no file system, network, processes
or timers. Each tool call the program makes still goes through the agent's environment, so Koog's event handlers,
tracing and OpenTelemetry see it like any other tool call.

When a task has many dependent steps, this saves most of the LLM round trips. On a 40-step arithmetic problem with
DeepSeek V4.1 Flash, code mode took 3 LLM calls instead of 39. It ran about 13 times faster and cost about 11 to 16
times less. The [calculator example](#example) reproduces this.

New to code mode? [docs/guide.md](docs/guide.md) explains it from the start, with diagrams. The rest of this README
is the detailed reference.

## Use

`CodeModeTool` is the `run_code` tool. Its description lists your tools as TypeScript-like signatures, with their
result types. Give it your tools, put its `toolRegistry` (your tools and itself) in the agent, and use the code-mode
strategy, which shows the LLM only `run_code`:

```kotlin
val codeMode = CodeModeTool(MyTools().asTools())

val agent = AIAgent(
    promptExecutor = executor,
    agentConfig = agentConfig,
    strategy = codeModeStrategy(codeMode),
    toolRegistry = codeMode.toolRegistry,
)
```

`run_code` is an ordinary Koog tool. It runs its program in whichever node executes the call, such as Koog's
`nodeExecuteTools`, `nodeExecuteTool` or the loop inside `subgraphWithTask`, and the program's tool calls go through
the agent's environment. The pieces `codeModeStrategy` is made of also build your own graphs:

- `subgraphWithCodeMode(codeMode, name)`: a subgraph that asks the LLM, runs its `run_code` calls with
  `nodeExecuteTools(parallel = true)`, sends the results back, and ends with the LLM's text answer. `name` prefixes its
  node names, so one strategy can hold several.
- `subgraphWithCodeMode<In, Out>(codeMode, name) { input -> task }`: the same loop, ending instead with the value of
  the first program that decodes as `Out`, without asking the LLM again. A program that fails or returns something
  else goes back to the LLM to fix.
- `codeModeToolSelection(codeMode, ...)`: a subgraph's `toolSelectionStrategy` that shows the LLM only `run_code`, and
  any other descriptors you pass, such as a finish tool.
- Koog's `subgraphWithTask(tools = listOf(codeMode)) { task }`: the LLM does the task in programs, then calls Koog's
  finish tool with the subgraph's output.

Several code-mode tools can live in one agent, each with its own name and tools, for example to keep one subgraph's
programs from calling another's tools:

```kotlin
val transfers = CodeModeTool(transferTools + sendMoney, name = "run_transfer_code")
val analysis = CodeModeTool(analysisTools, name = "run_analysis_code")

val agentStrategy = strategy<String, String>("banking") {
    val transfer by subgraphWithCodeMode(transfers, "transfer")
    val analyze by subgraphWithCodeMode(analysis, "analysis")
    // ... route to one of them
}
val toolRegistry = transfers.toolRegistry + analysis.toolRegistry
```

`CodeModeTool(registry)` takes every tool of a registry but other code-mode tools. A code-mode tool's tools can't
include another code-mode tool, two tools of the same name, or a tool named like itself.

### Calling tools from a program

Programs call tools as `await tools.<name>({ ...args })`. The program's completion value goes back to the LLM as JSON,
followed by anything it wrote with `console.log`. If the program fails, its `console.log` output still goes back, after
the error and the tool calls that completed before it.

A call's result is the tool's result as Koog encodes it to JSON (`ToolBase.encodeResult`), turned into a JavaScript
value:

| The tool returns | The program gets |
|---|---|
| `String` | a string |
| a number or `Boolean` | a number or a boolean |
| a `@Serializable` data class | an object with its fields |
| a `List` | an array |
| `null` | `null` |
| `Unit` | `{}` |

A failed call is thrown as an `Error` whose `message` is the text Koog would give the LLM: for a tool that fails with
`validate(...)`, the validation message; for a tool that throws an exception, Koog's message around it. A program that
doesn't catch it fails. `CodeModeToolTest`'s `a tool's result reaches the program as the JSON value Koog encodes it to`
checks each row.

Calls a program starts before it awaits any of them run at the same time. `run_code`'s description tells the LLM to
fan out this way:

```js
const [left, right, divisor] = await Promise.all([
  tools.plus({ a: 10, b: 20 }),
  tools.plus({ a: 5, b: 5 }),
  tools.minus({ a: 2, b: 11 }),
])
const product = await tools.multiply({ a: left, b: right })
return tools.divide({ a: product, b: divisor })
```

The first three calls run at the same time, each as its own Koog tool call. `Promise.all` rejects with
the first call that fails; use `Promise.allSettled` to keep the other results. `maxConcurrentToolCalls` (see
[Program limits](#program-limits)) caps how many run at once. In durable code mode the order their results reached
the program is journaled, and a replay delivers them in that order. [`examples/tone`](examples/tone) fans out over a
document's sentences, and [`examples/custom-subgraph`](examples/custom-subgraph) over several searches.

`run_code`'s description shows each tool as a signature, its description, and a line for each described argument:

```text
- tools.plus({ a: number, b: number }): Promise<number> // Adds two numbers.
    a: First addend.
- tools.analyze({ text: string }): Promise<{ tone: "POSITIVE" | "NEGATIVE", score: number, evidence: Array<string> }>
```

The result type comes from the tool's `resultType` serializer, as Koog's default JSON encodes it: fields with a default
are optional, and a sealed class's subclasses carry a `type` field. A type without a serializer, or whose shape is known
only at run time (`JsonElement`, open polymorphic or contextual types), shows as `unknown`, and objects nested more than
three deep as `object`. A tool that overrides `encodeResult` to return another shape is still described by its result
type, so describe that shape in its description.

When a tool can't take a call's arguments, the program gets how they don't match the tool's signature instead of
Koog's message, which would name the Kotlin code that decodes them:

```text
tools.plus({ a: number, b: number }) was called with arguments that don't match its signature: "b" must be number, got "two" (string); "c" is not an argument.
```

It names each missing, mistyped or unknown argument by its path, such as `"items[1].price"`, and its type as the
signature writes it. The call still goes through Koog first, so Koog's features see it and a tool that accepts the
arguments runs; only a failure to decode them, or a `ToolSet` method called without an argument it has no default for,
is rewritten. A tool's own failure keeps its message. A program that calls a tool that doesn't exist fails with
`TypeError: tools.compare is not a function. The tools are greaterThan, lessThan, proposeNumber.`

### Program results

`run_code`'s result is a `ProgramResult`: `ProgramResult.Success` with the program's value as a `JsonElement`, or
`ProgramResult.Failure` with the error's `kind` (a `ProgramFailureKind`, such as `PARSE_ERROR`, `EXECUTION_FAILURE` or
`TIMEOUT_EXCEEDED`), its `message`, for a limit, the `limit` it went over, and the `calls` that completed before it
failed; both carry the `logs`. The LLM reads it as text:

| Program | What the LLM reads | `isError` | Koog event |
|---|---|---|---|
| Returns a value | `{"n":3}`, then `console output:` and the logged lines, if any | `false` | `onToolCallCompleted` |
| Fails | Koog's `Tool with name 'run_code' failed to execute due to the error: …!` around `ExecutionFailure: Error: boom` (kind and message), a `Limit: …` line for a limit, the completed calls, then any console output | `true` | `onToolCallFailed` |

A program that didn't parse, threw an exception it didn't catch, or went over a limit is a failed tool call. Koog's
`onToolCallFailed` gets a `ProgramFailureException`, whose `result` is the `ProgramResult.Failure`; the LLM reads its
text inside Koog's message for a failed tool, with `isError = true`. A tool failure the program catches is not a
failure.

A failed program's tool calls have taken effect, so the LLM reads them with the error, one per line, so that its next
program can reuse their results instead of making them again:

```text
ExecutionFailure: TypeError: tools.propose is not a function. …

7 tool calls completed before the failure, and their effects took place; reuse their results instead of calling again:
tools.greaterThan({"value":50}) returned "NO"
tools.greaterThan({"value":25}) returned "YES"
…
```

`ProgramResult.Failure.calls` holds each one, as `ProgramResult.Call(tool, args, result)` or, for a call that failed,
`error`: every call whose tool returned before the program ended, in that order, whether or not the program used its
result; a call still running when it failed is not among them. In the text each call is cut to 300 characters and the
list to about 4,000 (`MAX_RENDERED_CALL_CHARS`, `MAX_RENDERED_CALLS_CHARS`); when they don't all fit, the latest are
listed, with how many earlier ones are left out. A durable run's failure lists its journal's records, so a replay lists
the same calls as the execution it recovers. A program can also log its progress with `console.log`, which survives a
failure too.

A strategy reads the result from the node's output without asking the LLM again or parsing its text:

```kotlin
val accept by node<ReceivedToolResults, Findings> { results ->
    results.programResults().single().decodeValue<Findings>() // ProgramFailureException if the program failed
}
edge(executeTools forwardTo accept onCondition { it.programResults().singleOrNull()?.decodeValueOrNull<Findings>() != null })
```

`ReceivedToolResult.programResult()` gives one call's result, failed or not, for any code-mode tool. A failed program's
result is read from the call's `ProgramFailureException`, which a checkpoint doesn't keep: after `Persistence` restores
a node's output, `programResult()` finds only successes. And `ProgramResult.of(event.toolResult)`
decodes the result an `onToolCallCompleted` event carries. The typed `subgraphWithCodeMode<In, Out>` ends a subgraph
with the program's value this way, as the custom-subgraph example's research subgraph does.

### Program limits

`CodeModeTool(tools, limits)` bounds each program with a `CodeModeLimits`; every limit is optional, and `null` means no
limit. A program that goes over one fails, and the LLM reads the limit's error kind, name and value, so it can rewrite
the program.

| Limit | Default | Error kind | What it bounds |
|---|---|---|---|
| `timeout` | 10 s | `TimeoutExceeded` | How long the program runs, counted by `clock` |
| `clock` | `Wall` | | `Wall`: wall-clock time from the program's start. `ThreadCpu`: CPU time of the program |
| `slice` | none | `SliceExceeded` | How long the program computes between two tool results |
| `maxSteps` | none | `StepExceeded` | Interpreter steps: a bound on work that doesn't depend on the machine |
| `maxHeapBytes` | none | `MemoryLimitExceeded` | The bytes the program's heap holds |
| `maxToolCalls` | none | `ToolCallLimitExceeded` | Tool calls per program; a call past it throws without running. Through a `for…of` or `finally`, the run ends as `ExecutionFailure` |
| `maxConcurrentToolCalls` | none | | Tool calls running at once; further calls wait |

Under the default `Wall` clock the timeout counts **time spent waiting for tools**: a program whose tools are slow, such
as a person answering, gets 10 seconds in total. To bound only the program's own computing, use
`CodeModeClock.ThreadCpu`, under which waits count on the wall clock up to ten times the timeout (a 10-second timeout
allows about 100 seconds of waiting), or set `slice` with a larger or `null` timeout. `slice` stops `while (true) {}`
quickly, but not a loop that keeps calling tools; `maxToolCalls` bounds that.

### Prompting for one program

`run_code`'s description already asks for one program per task, with independent calls under `Promise.all`. Saying
it again in the prompt helps, and where to say it depends on the agent:

- In an agent that is in code mode throughout, such as one on `codeModeStrategy`, put it in the system prompt.
  `examples/guesser` does: "Do all of the guessing in one program for the `run_code` tool".
- In an agent with several subgraphs, only some of them in code mode, every subgraph shares the system prompt, and one
  without `run_code` can't follow it. Put it in the code-mode subgraph's task instead, the message the subgraph starts
  with. `examples/custom-subgraph`'s `researchTask` does: its research subgraph starts with "Write one program for the
  `run_code` tool. It runs several web searches on different aspects of the topic at once with Promise.all", and its
  plan and write subgraphs get tasks of their own.

### Program inputs

Data the agent already holds, such as a document, a list of ids or an earlier result, can reach a program without the
LLM copying it into the program's source, where it would cost output tokens and could be dropped, changed or escaped
wrongly. Give the code-mode tool `ProgramInput`s; a program reads each as `inputs.<name>`, a read-only global:

```kotlin
val sentences = ProgramInput<List<String>>("sentences", "The document's sentences, in order.") { context ->
    sentencesOf(context.agentInput<String>())
}
val codeMode = CodeModeTool(ToneTools().asTools(), inputs = listOf(sentences))
```

```js
const analyses = await Promise.all(inputs.sentences.map((text) => tools.positive_tone_analyzer({ text })))
```

An input's value is computed from the agent's context each time the code-mode tool is called, so it can come from the
agent's input, from the agent's storage (where a node can put an earlier result), or be a constant. It is encoded as
JSON with its type's serializer, as Koog's default JSON encodes a tool's result. `run_code`'s description lists the
inputs after the tools, with their types, and tells the LLM to read them instead of writing their values into the
program:

```text
- inputs.sentences: Array<string> // The document's sentences, in order.
```

A code-mode tool has no inputs by default, and its programs then have no `inputs` global. `examples/tone` passes the
document's sentences this way.

### Tracing a program's calls

Each call a program makes is its own Koog tool event and `execute_tool <name>` span. Install `CodeModeTracing` to tie
them to the code-mode call that ran the program; `DurableCodeMode` does the same, so a durable agent needs neither:

```kotlin
installFeatures = {
    install(OpenTelemetry) { … }
    install(CodeModeTracing)
}
```

With it:

- **Spans.** A program's `execute_tool` spans are children of its `execute_tool run_code` span, so two programs run in
  parallel from one LLM response show as two trees.
- **Events.** A program call's `executionInfo` is the code-mode call's, one step down: its `partName` is the code-mode
  call's `eventId`. And its tool-call id, the call key `<runId>:<generation>:<callIndex>`, starts with the run id, which
  comes from the code-mode call's tool-call id (`DurableRuns.runId(sessionId, toolCallId)`, as in durable mode).
- **Metadata.** A tool reads where its call came from with `CodeModeTool.programCallOf(metadata)`: a `ProgramCall` with
  the code-mode tool's name, its call's tool-call id, the run id, the call key and the call id.

Without it, Koog gives a code-mode tool no way to learn its own call's id or event: the spans sit next to the
`run_code` span, in its node, the run id is random, and `ProgramCall.codeModeCallId` is `null`. `CodeModeTracing` runs
programs' calls through the agent's environment as the features installed before it left it, so install it after any
feature that replaces the environment, such as Koog's testing feature. If a feature installed after it intercepts the
environment's creation, the agent run fails as it starts, before its first node, with a `CodeModeSetupException`
naming that feature, which the supervisors don't retry.

To test a code-mode agent with Koog's testing feature, install `CodeModeTracing` (or `DurableCodeMode`) after it.
Koog's `MockEnvironment` drops tool calls' metadata, which is where a code-mode tool finds the agent's context, so
without one of them `run_code` fails. With one installed after it, a program runs, and its calls go through the testing
feature's mocks. The program's own tools still get no metadata from `MockEnvironment`, so in such a test
`CodeModeTool.programCallOf` and `CodeModeTool.callKeyOf` return `null` for them.

## Durable code mode

A program runs inside one Koog node, so `Persistence` can't checkpoint in the middle of it. Without more, a node that
dies 30 calls into a 40-call program runs it again from the start, repeating those 30 calls and their side effects.
Durable code mode makes a program run recoverable instead.

### What it guarantees

- **Journal.** Every tool result is appended to the program run's journal before the program receives it.
- **Replay.** Running the same program under the same run id replays the journal: calls it recorded get their recorded
  results, in the recorded order, without running; the rest run live. `Math.random` and `crypto` are seeded from the
  journal, so the program makes the same calls again. A run that finished returns its recorded output, its
  `ProgramResult` as JSON: a program that failed fails again with the same result, without running. A different
  program, different tool schemas, or different [program inputs](#program-inputs), under the same run id fails with
  `ProgramMismatchException`; a replay that departs from the journal fails with `ReplayDivergedException`. The inputs
  are part of the program hash rather than journaled, so a recovery must compute the same values, as an input taken
  from the agent's input or a checkpointed node's output does. The journal's header also names the code-mode tool that
  ran the program (`JournalHeader.codeModeToolName`).
- **At least once for the call in flight.** A call that was running when the node died runs again on recovery. Each
  call has a stable call key, `<runId>:<generation>:<callIndex>`, the same in every attempt, which a tool reads from its
  `ToolCallMetadata` with `CodeModeTool.callKeyOf` to apply its effect once (see
  [Tools with side effects](#tools-with-side-effects)). The generation is drawn when the run's journal is created, so a
  run deleted and run again gets new call keys.
- **Fencing.** Each attempt claims the run's journal with a higher epoch. A node that was presumed dead and is still
  running can't append any more: it fails with `FencedOutException`, and no call of its runs after that.
- **Snapshots are an accelerator.** With a snapshot store, a run saves its VM about every `snapshotEvery` results (32
  by default; set it with `installDurableCodeMode(storage) { snapshotEvery = … }`), and a recovery resumes from the
  latest snapshot and replays only the journal after it. A snapshot is used only on the psychoscript build that wrote
  it; otherwise, or if the store fails, recovery replays the whole journal with the same result.

Snapshots aren't taken at fixed counts. Once `snapshotEvery` more results have been delivered, the run asks
psychoscript to stop at its next step boundary. More results can arrive before it stops, so a snapshot may cover more
than `snapshotEvery` results: with `snapshotEvery = 2`, the first snapshot may cover 3. If psychoscript refuses to stop
there, the run skips that snapshot and asks again after another `snapshotEvery` results. A test should not expect a
snapshot at a particular count. Wait for the store to hold one covering at least the count you need, as
`examples/journal-memory` and `examples/journal-postgres` do before they crash.

`FencedOutException`, `ProgramMismatchException`, `ReplayDivergedException` and `DurableCodeModeSetupException` stop the
agent run instead of reaching the LLM, and the supervisors don't retry them; a journal store's own errors also stop it,
and are retried. See [After a supervisor gives up](#after-a-supervisor-gives-up) for what to do with such a session.
Each execution of a durable run reports what it replayed, ran live, or resumed from a snapshot as a `ProgramRunReport`,
through `DurableCodeMode`'s `onProgramRun`. `ProgramRunSpanAdapter`, in the `koog-codemode-opentelemetry` module, puts
it on the `run_code` span. Its `unjournaledCalls` counts the calls that started but whose results never reached the
journal, such as the call in flight at a crash: their effects may have happened, and a recovery runs them again.

### Tools with side effects

A tool that changes the world must make the call in flight at a crash safe to run again. Four rules apply:

- **Return the original result.** A call key seen before must get the result the first call returned, not just skip the
  effect: otherwise the recovered program may take another path, or diverge from its journal.
- **Only a `ToolBase` sees the key.** Koog passes a call's metadata to `ToolBase.execute(args, metadata)`; `@Tool`
  methods of a `ToolSet` and `Tool` subclasses don't receive it, so they can't dedupe.
- **A crash between the effect and its record repeats the effect,** unless the tool's storage writes both in one
  transaction, such as a payment and its idempotency row.
- **The key is stable only in durable code mode,** with a shared journal store, `Persistence` restoring the LLM response
  that made the `run_code` call, and the same session id. Without `DurableCodeMode` each execution draws a new
  generation, so no key repeats.

`IdempotencyStore` stores a result by call key, and `once` applies an effect once per key, returning the recorded result
on a repeat:

```kotlin
class SendMoney(private val idempotency: IdempotencyStore) : ToolBase<SendMoney.Args, Receipt>(…) {
    override suspend fun execute(args: Args, metadata: ToolCallMetadata): Receipt {
        val callKey = checkNotNull(CodeModeTool.callKeyOf(metadata)) { "sendMoney runs only in code mode" }
        return idempotency.once(callKey) { payments.send(args) }
    }
}
```

`InMemoryIdempotencyStore` keeps the results in the process, as `InMemoryJournalStore` keeps journals; across nodes,
implement `IdempotencyStore` on storage they share, ideally the storage the effect writes to. An effect that throws
records nothing and runs again on recovery, so record a failure the program should see the same way as a result.
`examples/banking` and `examples/projectgen` use it.

### Wiring

Install durable code mode with `installDurableCodeMode`, on stores that outlive the agent instance, and run the agent
with a stable session id. It installs Koog's `Persistence` on `DurableStorage.checkpoints`, checkpointing after every
node, then `DurableCodeMode` on the journal and snapshots. Install it **after** event handlers and OpenTelemetry: a
code-mode call that must stop the agent run (see above) is reported to `onToolCallFailed` only for features installed
before `DurableCodeMode`. Every code-mode tool in the agent is durable. The run id of each program run is
`DurableRuns.runId(sessionId, toolCallId)`: the session id, with `\` and `:` escaped as `\\` and `\:`, then `:` and the
code-mode call's id, such as `order-42:call-1`.

Durable code mode checks the wiring mistakes that would recover nothing, or the wrong thing:

- `journal` has no default: installing `DurableCodeMode` without one fails. A store created per agent instance would
  leave a supervisor's next attempt, usually a new instance, with an empty journal.
- A code-mode call fails the agent run with `DurableCodeModeSetupException`, which the supervisors don't retry, when
  `Persistence` isn't installed (a retry would ask the LLM again and get new tool-call ids), when the call has no
  tool-call id, or when another tool call in the session's prompt has the same id (a provider or mock that reuses ids
  would get the other run's recorded result). The last check sees only the calls the prompt still holds.

In one process, with `LocalSupervisor` retrying a session whose agent run throws:

```kotlin
val storage = DurableStorage(
    journal = InMemoryJournalStore(),
    checkpoints = InMemoryPersistenceStorageProvider(),
    snapshots = InMemorySnapshotStore(), // optional
)

fun buildAgent() = AIAgent(
    promptExecutor = executor,
    agentConfig = agentConfig,
    strategy = codeModeStrategy(codeMode),
    toolRegistry = codeMode.toolRegistry,
    installFeatures = {
        handleEvents { /* ... */ }
        installDurableCodeMode(storage) { onProgramRun { report -> println(report) } }
    },
)

val planner = SupervisedAgent("planner", String.serializer(), String.serializer()) { input, sessionId ->
    buildAgent().use { it.run(input, sessionId) }
}
val answer = LocalSupervisor().run(planner, sessionId = "order-42", input = "…")
```

`install(Persistence)` and `install(DurableCodeMode) { journal = …; snapshots = … }` by hand do the same, for a
`Persistence` configured otherwise.

Install `DurableCodeMode`, or call `installDurableCodeMode`, last. A code-mode call that must stop the agent run is
reported as failed only to the features installed before it, so an event handler or OpenTelemetry installed after it
would miss that failure. Both rules are checked. Installing `DurableCodeMode` without `Persistence` installed before it
throws `DurableCodeModeSetupException`. An agent with features installed after `DurableCodeMode` fails as each run
starts, before its first node, with a `DurableCodeModeSetupException` naming them. Koog's debugger is the exception,
since Koog installs it itself.

Koog doesn't publish the order in which features were installed, so both order checks, this one and `CodeModeTracing`'s,
read it from Koog's pipeline by reflection. On a Koog release that stores it differently, they log a warning and are
skipped.

Across nodes, with `TemporalSupervisor` (module `koog-codemode-temporal`) moving a session to another worker when its
node stops heartbeating, and the JDBC stores (module `koog-codemode-jdbc`) on PostgreSQL:

```kotlin
JdbcSchema.create(dataSource)
val checkpoints = PostgresPersistenceStorageProvider(Database.connect(dataSource))
checkpoints.migrate()
installDurableCodeMode(
    DurableStorage(JdbcJournalStore(dataSource), checkpoints, JdbcSnapshotStore(dataSource)),
)

// On every worker node:
registerSupervisedAgents(factory.newWorker("agents"), listOf(planner))
factory.start()

// Anywhere:
val answer = TemporalSupervisor(client, taskQueue = "agents").run(planner, "order-42", "…")
```

The checkpoints need a store every node can read too. Koog ships one for PostgreSQL,
`PostgresPersistenceStorageProvider` in `ai.koog:agents-features-sql`, built on Exposed
(`org.jetbrains.exposed.v1.jdbc.Database`); `migrate()` creates its `agent_checkpoints` table. The same module has MySQL and H2 providers. If you set its `ttlSeconds`, keep it longer
than a session can be retried: a retry that finds no checkpoint asks the LLM again, which gives its calls new ids and
so new program runs.

[`examples/journal-postgres`](examples/journal-postgres) keeps journals, snapshots and checkpoints in one PostgreSQL
database this way. [`examples/durable`](examples/durable) does the Temporal setup end to end and tests a failover
between two workers. See also the READMEs of [`jdbc`](jdbc/README.md) and [`temporal`](temporal/README.md).

### After a supervisor gives up

A supervisor that gives up on a session (`SupervisedSessionFailedException`) leaves the session's journals as they
were. `DurableRuns(journal, snapshots)`, given the stores the agents use, inspects and cleans them up:

```kotlin
val runs = DurableRuns(journals, snapshotStore)
runs.runsOf("order-42").forEach { run -> println("${run.runId}: ${run.journal.calls.size} calls, ${run.result}") }
runs.abandon("order-42:call-1", "The order system is down; tell the user.")
runs.delete("order-42:call-1") // a finished or abandoned run only, once the supervisor has stopped
runs.deleteFinishedBefore(Clock.System.now() - 30.days) // retention
```

- `runsOf(sessionId)` lists the session's runs, and no other session's: each `DurableRun` has the `journal` (epoch,
  records, header) and, once finished, the `result`.
- `abandon(runId, reason)` ends an unfinished run. It takes the run's next epoch, which fences out an owner still
  running it, and records a `ProgramResult.Failure` of kind `ProgramFailureKind.ABANDONED` with `reason` and the
  journal's calls. Running the session again then gives the LLM that failure for the program, instead of replaying it,
  and the LLM can write a new program for what is left. It also deletes the run's snapshots.
- `delete(runId)` deletes a finished or abandoned run's journal and snapshots. Running the session again then runs that
  program from the start, at epoch 1, making its calls again under call keys of a new generation, so tools that dedupe
  on the key run them. A run that hasn't finished can't be deleted: abandon it first.
- `deleteFinishedBefore(startedBefore, sessionId)` deletes the finished runs that started before a time, of one session
  or all, and returns their ids. It goes through `JournalStore.deleteFinishedBefore` (one `DELETE` in PostgreSQL).
  Nothing else removes journals:
  `InMemoryJournalStore` keeps them for as long as the process lives, and the JDBC and Redis stores keep them for good.

What to do depends on why the last attempt failed:

| Last failure | What it means | What to do |
|---|---|---|
| A retryable failure, after `maxAttempts` | The journal is intact | Run the session again: it resumes. Or abandon the run, so that the LLM moves on |
| `ReplayDivergedException` | The program or its tools changed, or the program isn't deterministic | Abandon the run, so that the LLM reads it as failed and moves on; or abandon and delete it, to run the program again from the start |
| `ProgramMismatchException` | Another program, or other tool schemas, under a journaled run id | Abandon and delete the run, so that the new program gets a journal of its own; abandoning alone doesn't help, since the program is checked first |
| `FencedOutException` | Another owner took the run over, or, with `TemporalSupervisor`, attempt numbers started again at 1 | With `LocalSupervisor`, let the other owner finish, or run the session again. With `TemporalSupervisor`, rerun under a new session id, or abandon the session's unfinished runs and run it again |
| `DurableCodeModeSetupException` | `Persistence` is not installed before `DurableCodeMode`, features are installed after it, or the LLM gave a `run_code` call no id, or one another call has | Fix the agent's setup or the provider; the session's journals are untouched |
| `CodeModeSetupException` | `CodeModeTracing` is installed before a feature that transforms the agent's environment | Install `CodeModeTracing` after it |

Abandon and delete runs only once their supervisor has stopped running the session. Abandoning takes the run's next
epoch, which may be above `TemporalSupervisor`'s attempt numbers; that does no harm, since an execution fenced out of a
finished run still returns its recorded result. Deleting a run forgets its epochs, so an owner still running the old
run could write to a new run under the same id once that reaches its epoch.

### Extension points

- `JournalStore`: `claim`, `recordCall`, `complete` and `read`, plus `listRunIds`, `delete` and
  `deleteFinishedBefore` for `DurableRuns`. It needs one capability, a conditional write that rejects a call recorded
  at an old epoch. `InMemoryJournalStore` and `JdbcJournalStore` implement it, and
  [`examples/journal-redis`](examples/journal-redis) shows how to write one, on Redis. `deleteFinishedBefore` defaults
  to reading each run, which a store should replace with a bulk delete if it can.
- `SnapshotStore`: `put`, `latest` and `delete`, with no fencing. `InMemorySnapshotStore` and `JdbcSnapshotStore`
  implement it. The library saves and asks for snapshots of build `ProgramSnapshot.currentBuild`.
- `Supervisor`: runs a session's attempts until one completes, each with an `Attempt(sessionId, number, epoch)` in its
  coroutine context. A supervisor that can run two attempts of a session at once must give increasing epochs; one that
  runs them one after another in one process gives `null`, each journal's next epoch. `LocalSupervisor` and
  `TemporalSupervisor` implement it.

Each interface's KDoc is its contract, and the library's test fixtures check an implementation against it: extend
`JournalStoreContract`, `JournalStoreNodesContract` (two store instances on one backend racing, as nodes do),
`SnapshotStoreContract` or `SupervisorContract` in your tests, with
`testImplementation(testFixtures("dev.alessandrojcm:koog-codemode:0.1.0"))`. `SupervisorContract` hands your factory
the agents each test runs and its maximum number of attempts, so a distributed supervisor can register the agents on
its workers before any session starts.

### Limits

- `Date.now` (and `console.time`) is frozen for the whole program run, so programs can't measure elapsed time.
- Only tools extending `ToolBase` receive the call key; `Tool` subclasses and `@Tool` methods can't dedupe on it.
- The LLM provider must give tool calls ids: a `run_code` call without one fails the agent run, since its run id
  wouldn't be stable.
- Resetting a session's Temporal workflow restarts its attempt numbers, and with them its epochs, at 1. It is not
  supported. Likewise, once Temporal's retention period has removed a closed session's workflow, running that session
  id again starts at attempt 1. Its finished runs still return their recorded results, but an unfinished run is fenced
  out by its old journal. Rerun a session under a new session id, or abandon its unfinished runs first (see
  [After a supervisor gives up](#after-a-supervisor-gives-up)).
- Run ids of sessions whose ids contain `\` or `:` changed when run ids became separator-safe: finish or abandon such
  sessions' runs before upgrading from a version that used `<session id>:<tool-call id>` as it was. Likewise call keys
  gained the generation: a call in flight across the upgrade runs again under a new key.
- While a recovering run replays, its computation runs on the thread polling it rather than psychoscript's worker
  thread, so a replay that stalls (waits for a result whose call the program never makes) can be detected and fails
  with `ReplayDivergedException` instead of hanging. That lasts until every journaled result is delivered, or, with
  snapshots, until the next snapshot.
- Replayed calls run no tool, so they emit no Koog tool events or spans; the report shows them.
- `CodeModeLimits` are not part of the program hash: a run may resume under other limits. `maxToolCalls` counts every
  call of the run, replayed ones and those behind a snapshot included, so a resumed run can't exceed it; a refused call
  is never journaled. Only calls that run a tool count toward `maxConcurrentToolCalls`. A replay under lower limits
  than the run was journaled with may stop earlier than the original, or diverge from its journal.
- Program inputs are part of the program hash, not journaled: an input whose value differs between attempts, such as
  one read from a clock, fails the recovery with `ProgramMismatchException`. Snapshots hold the inputs with the rest
  of the run's state, so large inputs make them larger.

[ADR 0001](../docs/adr/0001-durable-code-mode-journal-and-replay.md), [0002](../docs/adr/0002-supervision-is-a-pluggable-adapter.md),
[0003](../docs/adr/0003-snapshots-are-a-replay-accelerator.md) and
[0004](../docs/adr/0004-program-inputs-are-hashed-and-calls-are-traced-below-their-program.md) record the design and its
trade-offs.

## Testing

The library's test fixtures (`testImplementation(testFixtures("dev.alessandrojcm:koog-codemode:0.1.0"))`) let Koog's
mock executor stand in for the LLM:

- `mockLLMProgram(program, toolCallId, toolName)` answers with one code-mode call of `program`. Durable code mode
  needs a `toolCallId`, since the run id is made from it.
- `mockLLMPrograms(programs, toolName)` answers with one response that calls the code-mode tool once per program,
  which `subgraphWithCodeMode` runs in parallel.
- The store and supervisor contract suites, described under [Extension points](#extension-points).

To simulate a node dying in a test of durable code mode, throw an `Error` from a tool, not an `Exception`:

```kotlin
class NodeCrash : Error("simulated node crash")
```

Koog's environment turns an `Exception` a tool throws into a failed tool call. The program receives it as a thrown
`Error` it can catch, and the agent run goes on, so the supervisor has nothing to recover from. An `Error` gets past
Koog and ends the agent run, as a crash would, and `LocalSupervisor` runs the session again. The tests in `src/test`,
`examples/projectgen`, `examples/custom-subgraph` and `examples/journal-redis` all crash this way, and
`examples/journal-memory` throws its `SimulatedCrash`, an `Error` too. An exception thrown outside any tool, such as
from a journal store wrapped for the test, also ends the agent run: `examples/banking` crashes that way.

Don't assert that a snapshot covers an exact number of results; see [snapshots](#what-it-guarantees).

## Example

`examples/calculator` ports Koog's Calculator notebook. It runs either with plain tool calling, as the notebook does,
or in code mode, against [OpenCode Go](https://opencode.ai/docs/console/go/). It shows a complete setup: the tool
registry, a code-mode subgraph, and event handlers that print each tool call, including the calls a program makes.
Its tests use Koog's mock executor and need no network.

Live runs need an OpenCode Go key in `OPENCODE_KEY`. The mise tasks read it from the keychain through fnox (`fnox.toml`
at the repository's root):

```sh
mise run calculator --code-mode "(10 + 20) * (5 + 5) / (2 - 11)"
mise run calculator:compare 3   # one multi-step problem, 3 runs per mode
```

Without mise, run `OPENCODE_KEY=... ./gradlew :examples:calculator:run --args="--code-mode <expression>"`. For the
comparison, run `:examples:calculator:compare --args="<runs> [TOOL_CALLING|CODE_MODE]"`. The comparison prints wall
time, LLM calls, tool calls, tokens and an estimated cost for each run. Set `OPENCODE_GO_MODEL=subq-savant-1.4-free` to
run it on a free model. Every other example that talks to an LLM has the same comparison; see
[`examples/README.md`](examples/README.md#before-and-after).

`examples/durable` is durable code mode end to end, described [above](#durable-code-mode). Its test needs no network.

[`examples/README.md`](examples/README.md) lists every example: what it shows, which API it uses, and how to run it.

## API reference

`mise run docs` (or `./gradlew :dokkaGenerate`) generates the KDoc of the library, its test fixtures and the `jdbc` and
`temporal` adapters as one HTML site in `kotlin/build/dokka/html`. Each module's page comes from its `Module.md`; the
library's has a table of which class to start from for each task. Declarations link to their source on GitHub and to
Koog's and kotlinx's API docs.

## Depend on it

Releases are published to this repository's GitHub Packages Maven registry. Reading from it takes a GitHub token with
the `read:packages` scope, even for a build on your machine. Add the registry to `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven("https://maven.pkg.github.com/alessandrojcm/koog-codemode") {
            name = "koogCodemode"
            // From the Gradle properties koogCodemodeUsername (your GitHub login) and koogCodemodePassword (the token),
            // for example in ~/.gradle/gradle.properties.
            credentials(PasswordCredentials::class)
        }
    }
}
```

and add the dependency, with the latest version from this repository's
[tags](https://github.com/alessandrojcm/koog-codemode/tags):

```kotlin
dependencies {
    implementation("dev.alessandrojcm:koog-codemode:0.1.0")
    // Optional: the JDBC journal and snapshot stores, the Temporal supervisor, and program run reports on
    // OpenTelemetry spans.
    implementation("dev.alessandrojcm:koog-codemode-jdbc:0.1.0")
    implementation("dev.alessandrojcm:koog-codemode-temporal:0.1.0")
    implementation("dev.alessandrojcm:koog-codemode-opentelemetry:0.1.0")
}
```

It brings Koog's agents and its `Persistence` feature (`agents-features-snapshot`), which durable code mode's API
takes, and `koog-codemode-ffi`, the native library. The library's store and supervisor contract suites are its test
fixtures: `testImplementation(testFixtures("dev.alessandrojcm:koog-codemode:0.1.0"))`. Pass
`--enable-native-access=ALL-UNNAMED` to the JVM to silence the JDK's warning about JNI.

The published JAR carries the native library for Linux on x86_64 and aarch64 (built on Ubuntu 24.04, so it needs glibc
2.39 or later) and macOS on Apple silicon. On another platform, point the system property `koog.codemode.library` at a
`koog_codemode` library built for it.

To build from source instead, for example to try an unreleased change, use a Gradle composite build: check this
repository out next to your project, add `includeBuild("../koog-codemode/kotlin")` to `settings.gradle.kts`, and keep
the same dependencies. The build compiles the native library with cargo for the machine it runs on, so the consuming
build needs Rust too (see [Build](#build)), and that JAR carries the library for that platform only.

### Releasing

Every merge to `main` that passes CI is published. `.github/workflows/publish.yml` raises the last number of the latest
`v<version>` tag by one (the first release is 0.1.0), builds the native library on Linux x86_64, Linux aarch64 and
macOS, bundles them in one `koog-codemode-ffi` JAR, tags the commit, and publishes every artifact as that version. If
publishing fails, the next merge publishes under a new version.

To move to a new minor or major version, push a tag for it yourself, for example `v0.2.0`. That publishes nothing: the
next merge becomes 0.2.1. `version` in `gradle.properties` is what local builds use.

## Layout

In this directory, the root of the Gradle build:

- `src/`: the Koog API, durable code mode, and `LocalSupervisor`. `src/testFixtures` holds the store and supervisor
  contract suites, and `mockLLMProgram` for tests with Koog's mock executor.
- `jdbc/`: `koog-codemode-jdbc`, the PostgreSQL journal and snapshot stores.
- `temporal/`: `koog-codemode-temporal`, the Temporal supervisor.
- `opentelemetry/`: `koog-codemode-opentelemetry`, `ProgramRunSpanAdapter`, which puts durable program run reports on
  OpenTelemetry spans.
- `examples/calculator`: the calculator example.
- `examples/tone`: Koog's Tone notebook, with one program that fans out to every tone tool for every sentence.
- `examples/guesser`: Koog's Guesser notebook, with the whole binary search as one program.
- `examples/custom-subgraph`: Koog's CustomSubgraph example, with its research subgraph in code mode.
- `examples/banking`: Koog's Banking notebook, with two code-mode tools and transfers that are durable and deduped on
  the call key.
- `examples/projectgen`: Koog's SubgraphWithTask project generator, with durable file and command tools.
- `examples/durable`: the durable code mode example.
- `examples/journal-memory` and `examples/journal-postgres`: durable code mode on the existing journal stores, in
  memory in one process, and on PostgreSQL in Docker across two processes.
- `examples/journal-redis`: extending durable code mode with your own storage, with journal and snapshot stores on Redis
  tested against Redis in Docker.
- `examples/support`: what the examples share: OpenCode Go for their live runs, and the before-and-after comparisons.
- `ffi/`: the native library's JVM module. Its Kotlin bindings are generated with UniFFI's JNI backend at build time,
  and `NativeLibrary` loads the library from the JAR.

Elsewhere in the repository:

- [`rust/`](../rust): the native library, a Rust crate wrapping psychoscript.
- `tear/`: property and model tests with [tear](https://github.com/anomalyco/tear), outside `mise run check` (see its
  [README](../tear/README.md)).

## Build

Building works on macOS, Linux and Windows. `mise run` tasks work from any directory of the repository; run `./gradlew`
and other commands with relative paths in this one, `kotlin/`. Choose one way:

- **With [mise](https://mise.jdx.dev):** run `mise install`, then `mise run check`. [`mise.toml`](../mise.toml) pins the
  JDK, Gradle, Rust and ktlint, and runs cargo through [mr boxington](https://mr-boxington.jdx.dev) (mbx), which caches
  the native library's compilations and restores them in any checkout or worktree on the machine, and in CI.
- **Without mise:** install [rustup](https://rustup.rs) and any JDK 17 or later, then run `./gradlew check`. rustup
  installs the Rust version pinned in `rust/rust-toolchain.toml`, and Gradle downloads the JDK 27 the build
  compiles with.

`mise run check` is the gate: ktlint, compilation with warnings as errors, detekt, and the tests. `./gradlew check`
runs the same checks except ktlint. `mise run fmt` fixes formatting. CI runs both routes: mise on
Linux and macOS, and the plain route on Windows.
