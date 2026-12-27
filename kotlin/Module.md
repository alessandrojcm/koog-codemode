# Module koog-codemode

Code mode for [Koog](https://github.com/JetBrains/koog) agents. Normally an agent's LLM asks for one tool call at a
time, and every result goes back to the LLM before the next step. In code mode the LLM writes one short JavaScript
program that calls your tools, and this library runs it. A task with many steps then takes one or two LLM requests
instead of one per step.

New to code mode? Read the
[guide](https://github.com/alessandrojcm/koog-codemode/blob/main/kotlin/docs/guide.md). It explains with diagrams how the
LLM sees your tools, how a program runs inside a Koog graph, and what the journal and the supervisor do. The
[examples](https://github.com/alessandrojcm/koog-codemode/blob/main/kotlin/examples/README.md) are complete, tested agents.

## Where to start in the API

| You want to | Start with |
|---|---|
| Put an agent in code mode | [CodeModeTool][dev.alessandrojcm.codemode.CodeModeTool] and [codeModeStrategy][dev.alessandrojcm.codemode.codeModeStrategy] |
| Use code mode in part of a larger graph | [subgraphWithCodeMode][dev.alessandrojcm.codemode.subgraphWithCodeMode] and [codeModeToolSelection][dev.alessandrojcm.codemode.codeModeToolSelection] |
| Limit how long a program runs or how many calls it makes | [CodeModeLimits][dev.alessandrojcm.codemode.CodeModeLimits] |
| Give a program data without the LLM copying it | [ProgramInput][dev.alessandrojcm.codemode.ProgramInput] |
| Read a program's return value in your own node | [programResults][dev.alessandrojcm.codemode.programResults] and [decodeValue][dev.alessandrojcm.codemode.decodeValue] |
| See a program's tool calls under its `run_code` call in traces | [CodeModeTracing][dev.alessandrojcm.codemode.CodeModeTracing] |
| Keep a program's progress when the process crashes | [installDurableCodeMode][dev.alessandrojcm.codemode.durable.installDurableCodeMode] and [LocalSupervisor][dev.alessandrojcm.codemode.supervision.LocalSupervisor] |
| Stop a tool from charging or writing twice after a crash | [IdempotencyStore][dev.alessandrojcm.codemode.durable.IdempotencyStore] |
| Store journals somewhere new, such as Redis | [JournalStore][dev.alessandrojcm.codemode.durable.JournalStore] and [SnapshotStore][dev.alessandrojcm.codemode.durable.SnapshotStore] |
| Clean up after a supervisor gives up on a session | [DurableRuns][dev.alessandrojcm.codemode.durable.DurableRuns] |
| Test an agent without an LLM | `mockLLMProgram`, in the `dev.alessandrojcm.codemode.testing` package of the test fixtures |

# Package dev.alessandrojcm.codemode

The `run_code` tool and the graph pieces that put it in an agent. Your tools go into a
[CodeModeTool][dev.alessandrojcm.codemode.CodeModeTool]. The LLM writes a program for it, and the program's return
value comes back as a [ProgramResult][dev.alessandrojcm.codemode.ProgramResult].

# Package dev.alessandrojcm.codemode.durable

Durable code mode, which lets a program survive a crash. Each tool result is saved in a journal before the program
receives it. When a supervisor runs the session again, the program runs again, and each call with a saved result gets
that result instead of running its tool. The in-memory stores here work within one process. The `koog-codemode-jdbc`
module has PostgreSQL stores for several machines. The `koog-codemode-opentelemetry` module shows what each run
replayed on its OpenTelemetry span.

The test fixtures add `JournalStoreContract`, `JournalStoreNodesContract` and `SnapshotStoreContract`. Extend them in
your tests to check a store you write.

# Package dev.alessandrojcm.codemode.supervision

A supervisor runs an agent session and starts a new attempt when one fails, so that the new attempt can pick up the
saved progress. [LocalSupervisor][dev.alessandrojcm.codemode.supervision.LocalSupervisor] retries in the same process.
The `koog-codemode-temporal` module's `TemporalSupervisor` can retry on another machine. The test fixtures add
`SupervisorContract`, for checking a supervisor you write.

# Package dev.alessandrojcm.codemode.testing

Test helpers. [mockLLMProgram][dev.alessandrojcm.codemode.testing.mockLLMProgram] makes Koog's mock LLM answer with a
program, so a test runs a real program against your real tools without an LLM. Add them with
`testImplementation(testFixtures("dev.alessandrojcm:koog-codemode:0.1.0"))`.
