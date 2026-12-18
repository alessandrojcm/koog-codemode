# koog-codemode

Code mode for [Koog](https://github.com/JetBrains/koog) agents. Instead of making one tool call per step, the LLM
writes a single JavaScript program that calls your tools. The program runs in
[psychoscript](https://crates.io/crates/psychoscript), a confined interpreter with no file system, network, processes
or timers. Each tool call the program makes still goes through the agent's environment, so Koog's event handlers,
tracing and OpenTelemetry see it like any other tool call.

When a task has many dependent steps, this saves most of the LLM round trips. On a 40-step arithmetic problem with
DeepSeek V4.1 Flash, code mode took 3 LLM calls instead of 39. It ran about 13 times faster and cost about 11 to 16
times less. The [calculator example](#example) reproduces this.

## Use

Code mode has three parts:

- `CodeModeTool`, the `run_code` tool. Its description lists your tools as TypeScript-like signatures.
- `nodeExecuteToolsInCodeMode()`, a node that executes tool calls as `nodeExecuteTools(parallel = true)` does. A
  `run_code` call runs its program in this node, and the program's tool calls go through the agent's environment.
- `codeModeToolSelection(codeMode)`, which limits the tools a subgraph shows the LLM to `run_code`.

Put your tools and `run_code` in the tool registry. In the subgraph, show the LLM only `run_code`:

```kotlin
val codeMode = CodeModeTool(MyTools().asTools().map { it.descriptor })

val toolRegistry = ToolRegistry {
    tools(MyTools()) // the environment runs these when a program calls them
    tool(codeMode)
}

val agentStrategy = strategy<String, String>("code-mode") {
    val solve by subgraph<String, String>(toolSelectionStrategy = codeModeToolSelection(codeMode)) {
        val callLLM by nodeLLMRequest()
        val executeTools by nodeExecuteToolsInCodeMode()
        val sendToolResults by nodeLLMSendToolResults()
        edge(nodeStart forwardTo callLLM)
        edge(callLLM forwardTo executeTools onToolCalls { true })
        edge(callLLM forwardTo nodeFinish onTextMessage { true })
        edge(executeTools forwardTo sendToolResults)
        edge(sendToolResults forwardTo executeTools onToolCalls { true })
        edge(sendToolResults forwardTo nodeFinish onTextMessage { true })
    }
    edge(nodeStart forwardTo solve)
    edge(solve forwardTo nodeFinish)
}
```

`run_code` only works inside `nodeExecuteToolsInCodeMode`; anywhere else it throws. Programs call tools as
`await tools.<name>({ ...args })`. They get back the tool's result as a value, and a failed call is thrown as an
`Error` carrying the message Koog would give the LLM. The program's completion value goes back to the LLM as JSON,
followed by anything it wrote with `console.log`. If the program fails, its `console.log` output still goes back, after
the error and the tool calls that completed before it.

### Program results

`run_code`'s result is a `ProgramResult`: `ProgramResult.Success` with the program's value as a `JsonElement`, or
`ProgramResult.Failure` with the error's `kind` (such as `ParseError`, `ExecutionFailure` or `TimeoutExceeded`), its
`message`, for a limit, the `limit` it went over, and the `calls` that completed before it failed; both carry the
`logs`. The LLM reads it as text:

| Program | What the LLM reads | `isError` | Koog event |
|---|---|---|---|
| Returns a value | `{"n":3}`, then `console output:` and the logged lines, if any | `false` | `onToolCallCompleted` |
| Fails | `ExecutionFailure: Error: boom` (kind and message), a `Limit: …` line for a limit, the completed calls, then any console output | `true` | `onToolCallFailed` |

A program that didn't parse, threw an exception it didn't catch, or went over a limit is a failed tool call. Koog's
`onToolCallFailed` gets a `ProgramFailureException`, whose `result` is the `ProgramResult.Failure`; the LLM reads the
same text it would for a success, with `isError = true`. A tool failure the program catches is not a failure.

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

`ReceivedToolResult.programResult()` gives one call's result, failed or not, and `ProgramResult.of(event.toolResult)`
decodes the result an `onToolCallCompleted` event carries. The custom-subgraph example ends its research subgraph with
the program's value this way.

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
| `maxToolCalls` | none | `ToolCallLimitExceeded` | Tool calls per program; a call past it throws without running |
| `maxConcurrentToolCalls` | none | | Tool calls running at once; further calls wait |

Under the default `Wall` clock the timeout counts **time spent waiting for tools**: a program whose tools are slow, such
as a person answering, gets 10 seconds in total. To bound only the program's own computing, use
`CodeModeClock.ThreadCpu`, under which waits count on the wall clock up to ten times the timeout (a 10-second timeout
allows about 100 seconds of waiting), or set `slice` with a larger or `null` timeout. `slice` stops `while (true) {}`
quickly, but not a loop that keeps calling tools; `maxToolCalls` bounds that. `CodeModeTool(tools, timeout)` is short
for `CodeModeTool(tools, CodeModeLimits(timeout = timeout))`.

Telling the LLM in the system prompt to do all of its work in one program for `run_code` helps.

Each program call appears as its own tool event and `execute_tool <name>` span, in the same node as the `run_code`
call, not nested under it.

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
  program, or different tool schemas, under the same run id fails with `ProgramMismatchException`; a replay that
  departs from the journal fails with `ReplayDivergedException`.
- **At least once for the call in flight.** A call that was running when the node died runs again on recovery. Each
  call has a stable call key, `<runId>:<callId>`, the same in every attempt, which a tool reads from its
  `ToolCallMetadata` under `CodeModeTool.CALL_KEY` to apply its effect once.
- **Fencing.** Each attempt acquires the run's journal with a higher epoch. A node that was presumed dead and is still
  running can't append any more: it fails with `FencedOutException`, and no call of its runs after that.
- **Snapshots are an accelerator.** With a snapshot store, a run saves its VM every `snapshotEvery` results (32 by
  default), and a recovery resumes from the latest snapshot and replays only the journal after it. A snapshot is used
  only on the psychoscript build that wrote it; otherwise, or if the store fails, recovery replays the whole journal
  with the same result.

`FencedOutException`, `ProgramMismatchException` and `ReplayDivergedException` stop the agent run instead of reaching
the LLM, and the supervisors don't retry them; a journal store's own errors also stop it, and are retried. See
[After a supervisor gives up](#after-a-supervisor-gives-up) for what to do with such a session. Each
execution of a durable run reports what it replayed, ran live, or resumed from a snapshot as a `ProgramRunReport`,
through `DurableCodeMode`'s `onProgramRun`; `ProgramRunSpanAdapter` puts it on the `run_code` span.

### Wiring

Install `DurableCodeMode` next to Koog's `Persistence`, with stores that outlive the agent instance, and run the agent
with a stable session id. The run id of each program run is `<session id>:<run_code tool-call id>`.

In one process, with `LocalSupervisor` retrying a session whose agent run throws:

```kotlin
val journals = InMemoryJournalStore()
val snapshotStore = InMemorySnapshotStore()
val checkpoints = InMemoryPersistenceStorageProvider()

fun buildAgent() = AIAgent(
    promptExecutor = executor,
    agentConfig = agentConfig,
    strategy = agentStrategy, // the code-mode strategy above
    toolRegistry = toolRegistry,
    installFeatures = {
        install(Persistence) { storage = checkpoints }
        install(DurableCodeMode) {
            journal = journals
            snapshots = snapshotStore // optional
        }
    },
)

val planner = SupervisedAgent("planner", String.serializer(), String.serializer()) { input, sessionId ->
    buildAgent().use { it.run(input, sessionId) }
}
val answer = LocalSupervisor().run(planner, sessionId = "order-42", input = "…")
```

Across nodes, with `TemporalSupervisor` (module `koog-codemode-temporal`) moving a session to another worker when its
node stops heartbeating, and the JDBC stores (module `koog-codemode-jdbc`) on PostgreSQL:

```kotlin
JdbcSchema.create(dataSource)
install(Persistence) { storage = checkpointsEveryNodeCanRead }
install(DurableCodeMode) {
    journal = JdbcJournalStore(dataSource)
    snapshots = JdbcSnapshotStore(dataSource)
}

// On every worker node:
registerSupervisedAgents(factory.newWorker("agents"), listOf(planner))
factory.start()

// Anywhere:
val answer = TemporalSupervisor(client, taskQueue = "agents").run(planner, "order-42", "…")
```

[`examples/durable`](examples/durable) does this end to end and tests a failover between two workers. See also the
READMEs of [`jdbc`](jdbc/README.md) and [`temporal`](temporal/README.md).

### After a supervisor gives up

A supervisor that gives up on a session (`SupervisedSessionFailedException`) leaves the session's journals as they
were. `DurableRuns(journal, snapshots)`, given the stores the agents use, inspects and cleans them up:

```kotlin
val runs = DurableRuns(journals, snapshotStore)
runs.runsOf("order-42").forEach { run -> println("${run.runId}: ${run.journal.records.size} calls, ${run.result}") }
runs.abandon("order-42:call-1", "The order system is down; tell the user.")
runs.delete("order-42:call-1") // a finished or abandoned run only
runs.deleteFinished(startedBefore = Clock.System.now() - 30.days) // retention
```

- `runsOf(sessionId)` lists the session's runs: each `DurableRun` has the `journal` (epoch, records, header) and, once
  finished, the `result`.
- `abandon(runId, reason)` ends an unfinished run. It takes the run's next epoch, which fences out an owner still
  running it, and records a `ProgramResult.Failure` of kind `Abandoned` with `reason` and the journal's calls. Running
  the session again then gives the LLM that failure for the program, instead of replaying it, and the LLM can write a
  new program for what is left. It also deletes the run's snapshots.
- `delete(runId)` deletes a finished or abandoned run's journal and snapshots. Running the session again then runs that
  program from the start, at epoch 1, making its calls again. A run that hasn't finished can't be deleted: abandon it
  first.
- `deleteFinished(startedBefore, sessionId)` deletes the finished runs that started before a time, of one session or
  all. Nothing else removes journals: `InMemoryJournalStore` keeps them for as long as the process lives, and the JDBC
  and Redis stores keep them for good.

What to do depends on why the last attempt failed:

| Last failure | What it means | What to do |
|---|---|---|
| A retryable failure, after `maxAttempts` | The journal is intact | Run the session again: it resumes. Or abandon the run, so that the LLM moves on |
| `ReplayDivergedException` | The program or its tools changed, or the program isn't deterministic | Abandon the run, so that the LLM reads it as failed and moves on; or abandon and delete it, to run the program again from the start |
| `ProgramMismatchException` | Another program, or other tool schemas, under a journaled run id | Abandon and delete the run, so that the new program gets a journal of its own; abandoning alone doesn't help, since the program is checked first |
| `FencedOutException` | Another owner took the run over, or, with `TemporalSupervisor`, attempt numbers started again at 1 | With `LocalSupervisor`, let the other owner finish, or run the session again. With `TemporalSupervisor`, rerun under a new session id, or abandon and delete the session's runs and run it again |

Abandoning takes the run's next epoch, so with `TemporalSupervisor`, which acquires with its attempt numbers, only
abandon runs of a session it has given up on. Deleting a run forgets its epochs: delete only runs whose supervisor has
stopped, since an owner still running the old run could otherwise write to a new run under the same id.

### Extension points

- `JournalStore`: `acquire`, `append`, `finish` and `read`, plus `runIds` and `delete` for `DurableRuns`. It needs one
  capability, a conditional write that rejects an append at an old epoch. `InMemoryJournalStore` and
  `JdbcJournalStore` implement it, and [`examples/journal-redis`](examples/journal-redis) shows how to write one, on
  Redis. `runIds` and `delete` default to throwing `UnsupportedOperationException`, so a store written before them
  still compiles, but can't be cleaned up.
- `SnapshotStore`: `put`, `latest` and `delete`, with no fencing. `InMemorySnapshotStore` and `JdbcSnapshotStore`
  implement it.
- `Supervisor`: runs a session's attempts until one completes, each with an `Attempt(sessionId, number, epoch)` in its
  coroutine context. A supervisor that can run two attempts of a session at once must give increasing epochs; one that
  runs them one after another in one process gives `null`, each journal's next epoch. `LocalSupervisor` and
  `TemporalSupervisor` implement it.

Each interface's KDoc is its contract, and the library's test fixtures check an implementation against it: extend
`JournalStoreContract`, `SnapshotStoreContract` or `SupervisorContract` in your tests, with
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
  id again starts at attempt 1 and is fenced out by its old journal. Rerun a session under a new session id, or delete
  its runs first (see [After a supervisor gives up](#after-a-supervisor-gives-up)).
- While a recovering run replays, its computation runs on the thread polling it rather than psychoscript's worker
  thread, so a replay that stalls (waits for a result whose call the program never makes) can be detected and fails
  with `ReplayDivergedException` instead of hanging. That lasts until every journaled result is delivered, or, with
  snapshots, until the next snapshot.
- Replayed calls run no tool, so they emit no Koog tool events or spans; the report shows them.
- `CodeModeLimits` are not part of the program hash: a run may resume under other limits. `maxToolCalls` counts every
  call of the run, replayed ones and those behind a snapshot included, so a resumed run can't exceed it; a refused call
  is never journaled. Only calls that run a tool count toward `maxConcurrentToolCalls`. A replay under lower limits
  than the run was journaled with may stop earlier than the original, or diverge from its journal.

[ADR 0001](docs/adr/0001-durable-code-mode-journal-and-replay.md), [0002](docs/adr/0002-supervision-is-a-pluggable-adapter.md)
and [0003](docs/adr/0003-snapshots-are-a-replay-accelerator.md) record the design and its trade-offs.

## Example

`examples/calculator` ports Koog's Calculator notebook. It runs either with plain tool calling, as the notebook does,
or in code mode, against [OpenCode Go](https://opencode.ai/docs/console/go/). It shows a complete setup: the tool
registry, a code-mode subgraph, and event handlers that print each tool call, including the calls a program makes.
Its tests use Koog's mock executor and need no network.

Live runs need an OpenCode Go key in `OPENCODE_KEY`. The mise tasks read it from the keychain through fnox
(`fnox.toml`):

```sh
mise run calculator --code-mode "(10 + 20) * (5 + 5) / (2 - 11)"
mise run calculator:compare 3   # one multi-step problem, 3 runs per mode
```

Without mise, run `OPENCODE_KEY=... ./gradlew :examples:calculator:run --args="--code-mode <expression>"`. For the
comparison, run `:examples:calculator:compare --args="<runs> [TOOL_CALLING|CODE_MODE]"`. The comparison prints wall
time, LLM calls, tool calls, tokens and an estimated cost for each run.

`examples/durable` is durable code mode end to end, described [above](#durable-code-mode). Its test needs no network.

## Depend on it

Nothing is published. Use it through a Gradle composite build: check this repository out next to your project, then
add to `settings.gradle.kts`:

```kotlin
includeBuild("../koog-codemode")
```

and add the dependency:

```kotlin
dependencies {
    implementation("dev.alessandrojcm:koog-codemode:0.1.0")
    // Optional: the JDBC journal and snapshot stores, and the Temporal supervisor.
    implementation("dev.alessandrojcm:koog-codemode-jdbc:0.1.0")
    implementation("dev.alessandrojcm:koog-codemode-temporal:0.1.0")
}
```

The build compiles the native library with cargo for the machine it runs on, so the consuming build needs Rust too (see
[Build](#build)). Pass `--enable-native-access=ALL-UNNAMED` to the JVM to silence the JDK's warning about JNI.

The JAR contains the native library only for the platform it was built on. To use a JAR on another platform, point the
system property `koog.codemode.library` at a `koog_codemode` library built for that platform.

## Layout

- `src/`: the Koog API, durable code mode, and `LocalSupervisor`. `src/testFixtures` holds the store and supervisor
  contract suites.
- `jdbc/`: `koog-codemode-jdbc`, the PostgreSQL journal and snapshot stores.
- `temporal/`: `koog-codemode-temporal`, the Temporal supervisor.
- `examples/calculator`: the calculator example.
- `examples/durable`: the durable code mode example.
- `examples/journal-memory` and `examples/journal-postgres`: durable code mode on the existing journal stores, in
  memory in one process, and on PostgreSQL in Docker across two processes.
- `examples/journal-redis`: extending durable code mode with your own storage, with journal and snapshot stores on Redis
  tested against Redis in Docker.
- `ffi/`: the native library. `ffi/rust` is a Rust crate wrapping psychoscript. Its Kotlin bindings are generated
  with UniFFI's JNI backend at build time, and `NativeLibrary` loads the library from the JAR.

## Build

Building works on macOS, Linux and Windows. Choose one way:

- **With [mise](https://mise.jdx.dev):** run `mise install`, then `mise run check`. `mise.toml` pins the JDK, Gradle,
  Rust and ktlint.
- **Without mise:** install [rustup](https://rustup.rs) and any JDK 17 or later, then run `./gradlew check`. rustup
  installs the Rust version pinned in `ffi/rust/rust-toolchain.toml`, and Gradle downloads the JDK 27 the build
  compiles with.

`mise run check` is the gate: ktlint, compilation with warnings as errors, detekt, and the tests. `./gradlew check`
runs the same checks except ktlint. `mise run fmt` fixes formatting. CI runs both routes, mise on Linux and the plain
route on Windows.
