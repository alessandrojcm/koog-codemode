# How code mode works

This guide assumes you have never heard of code mode. It explains what code mode does, how it fits into a Koog
agent, and what each part is for. Each section ends with the example project in [`examples/`](../examples) that shows
it working. The [README](../README.md) has the full details, and `mise run docs` builds the API reference.

## The parts of a Koog agent

Code mode is an addition to [Koog](https://github.com/JetBrains/koog), a Kotlin library for building AI agents. You
need five Koog ideas to follow this guide:

- **LLM**: the language model the agent talks to, such as GPT or Claude.
- **Tool**: a Kotlin function the LLM may ask the agent to run, such as `add(a, b)` or `sendMoney(...)`. The LLM reads
  each tool's name and description, then answers with "call this tool with these arguments".
- **Tool registry**: the list of tools the agent can run.
- **Strategy**: the agent's plan, drawn as a graph. Each box in the graph is a **node**, a step such as "ask the LLM"
  or "run the tools the LLM asked for". Each arrow is an **edge**. An edge can have a condition, such as "the LLM
  asked for a tool", that decides which node runs next.
- **Environment**: the part of Koog that runs a tool call. Koog's features, such as event handlers and OpenTelemetry
  tracing, watch every call that passes through it.

## The problem code mode solves

Without code mode, the LLM asks for one tool call at a time, and each tool result goes back to the LLM before the
next step. Ask an agent with `add` and `multiply` tools to work out `(2 + 3) * (4 + 5)`:

```mermaid
sequenceDiagram
    participant A as Agent
    participant L as LLM
    participant T as Your tools
    A->>L: What is (2 + 3) * (4 + 5)?
    L-->>A: call add(2, 3)
    A->>T: add(2, 3)
    T-->>A: 5
    A->>L: add returned 5
    L-->>A: call add(4, 5)
    A->>T: add(4, 5)
    T-->>A: 9
    A->>L: add returned 9
    L-->>A: call multiply(5, 9)
    A->>T: multiply(5, 9)
    T-->>A: 45
    A->>L: multiply returned 45
    L-->>A: The answer is 45
```

That is four LLM requests for two additions and a multiplication. Some LLMs can ask for independent calls, such as
the two additions, in one request. A step that needs an earlier result still needs a request of its own. Each request
is slow, and each one sends the whole conversation again, so it costs more as the conversation grows. A task with 40
dependent steps needs about 40 requests.

With code mode, the LLM gets a single tool, `run_code`. Instead of asking for one call, it writes a short JavaScript
program that makes all the calls. The library runs the program and gives the LLM its result:

```mermaid
sequenceDiagram
    participant A as Agent
    participant L as LLM
    participant P as Program sandbox
    participant T as Your tools
    A->>L: What is (2 + 3) * (4 + 5)?
    L-->>A: call run_code with a program
    A->>P: run the program
    par both additions at once
        P->>T: add(2, 3)
        T-->>P: 5
    and
        P->>T: add(4, 5)
        T-->>P: 9
    end
    P->>T: multiply(5, 9)
    T-->>P: 45
    P-->>A: the program returned 45
    A->>L: run_code returned 45
    L-->>A: The answer is 45
```

That is two LLM requests, and the number stays about the same however many steps the task has. On a 40-step
arithmetic problem, code mode needed 3 LLM requests instead of 39, and ran about 13 times faster.

The program runs in psychoscript, a JavaScript interpreter that this library carries as a native library. The program
has no file system, network, processes or timers. The only thing it can do outside itself is call the tools you gave
it.

## Your first code-mode agent

Start with ordinary Koog tools:

```kotlin
@LLMDescription("Arithmetic on whole numbers.")
class MathTools : ToolSet {
    @Tool
    @LLMDescription("Adds two numbers.")
    fun add(a: Int, b: Int): Int = a + b

    @Tool
    @LLMDescription("Multiplies two numbers.")
    fun multiply(a: Int, b: Int): Int = a * b
}
```

Then build the agent in code mode:

```kotlin
fun mathAgent(executor: PromptExecutor, model: LLModel): GraphAIAgent<String, String> {
    val codeMode = CodeModeTool(MathTools().asTools())
    return AIAgent(
        promptExecutor = executor,
        agentConfig = AIAgentConfig(
            prompt = prompt("math") { system("Do the arithmetic in one program for the run_code tool.") },
            model = model,
            maxAgentIterations = 10,
        ),
        strategy = codeModeStrategy(codeMode),
        toolRegistry = codeMode.toolRegistry,
    )
}

val answer = mathAgent(executor, model).run("What is (2 + 3) * (4 + 5)?")
```

`executor` and `model` are the usual Koog choices of LLM client and model. The three code-mode lines are explained in
the next two sections. [`examples/calculator`](../examples/calculator) is this agent with more tools, and it can also
run without code mode so you can compare the two.

## How your tools reach the LLM and the program

`CodeModeTool(MathTools().asTools())` creates the `run_code` tool from your tools. Your tools then appear in two
different places:

```mermaid
flowchart LR
    tools["Your tools<br/>add, multiply"] --> cm["CodeModeTool<br/>the run_code tool"]
    cm -->|"its description lists your tools"| llm["What the LLM is offered:<br/>only run_code"]
    cm -->|"codeMode.toolRegistry"| reg["The agent's tool registry:<br/>add, multiply and run_code"]
```

The LLM is offered only `run_code`. `codeModeStrategy` sets that up. Your tools appear inside `run_code`'s
description, written as JavaScript functions. This is the exact text the LLM reads for `MathTools`:

```text
Runs a JavaScript program and returns its completion value as JSON; top-level `await` and `return` work.
The program has no I/O. It reaches the outside only through these async functions, each taking one object of named arguments:
- tools.add({ a: number, b: number }): Promise<number> // Adds two numbers.
- tools.multiply({ a: number, b: number }): Promise<number> // Multiplies two numbers.
Write one program for the whole task, running independent calls together with `Promise.all`. A tool's error is thrown in the program. `console.log` output is returned too, even if the program fails; a failed program's result also lists the tool calls that completed before it failed.
```

The agent's registry still holds your tools, because the program's calls run through the agent like any other tool
call. That is why the agent gets `codeMode.toolRegistry` and not a registry of its own.

## What happens when the program runs

The LLM answers with a `run_code` call whose argument is a program, such as:

```js
const [x, y] = await Promise.all([tools.add({ a: 2, b: 3 }), tools.add({ a: 4, b: 5 })])
return tools.multiply({ a: x, b: y })
```

`Promise.all` starts both additions at once. When both finish, the program multiplies the results and returns 45.
Inside the agent, each `tools.add(...)` goes from the sandbox back into Kotlin and through Koog's environment:

```mermaid
sequenceDiagram
    participant N as Koog node<br/>run the tool calls
    participant C as CodeModeTool
    participant R as psychoscript sandbox
    participant E as Koog environment
    participant T as MathTools.add
    N->>C: run_code(program)
    C->>R: start the program
    R->>C: the program calls tools.add({ a: 2, b: 3 })
    C->>E: run tool add with { a: 2, b: 3 }
    Note over E: event handlers and tracing<br/>see this call
    E->>T: add(2, 3)
    T-->>E: 5
    E-->>C: 5
    C-->>R: tools.add returns 5
    Note over R: the program continues<br/>with the next calls
    R-->>C: the program returns 45
    C-->>N: run_code's result is 45
```

Each call the program makes is an ordinary Koog tool call, so your logs and traces show `add`, `add` and `multiply`
as if the LLM had asked for them.

The program can also go wrong. If a tool fails, the program gets a JavaScript error it can catch. If the program
throws, doesn't parse, or runs too long, `run_code` fails. The LLM then reads the error, along with the tool calls that
finished before it, and can write a corrected program.

## Where code mode sits in the agent's graph

`codeModeStrategy(codeMode)` builds this graph:

```mermaid
flowchart TD
    start((start)) --> ask["Ask the LLM"]
    ask -->|"the LLM called run_code"| run["Run the tool calls<br/>the program runs here"]
    ask -->|"the LLM answered in text"| finish((finish))
    run --> send["Send the results to the LLM"]
    send -->|"the LLM called run_code again"| run
    send -->|"the LLM answered in text"| finish
```

The whole program, with all its tool calls, runs inside the single "Run the tool calls" node. Usually the loop goes
round once. The LLM writes a program, reads its result, and answers. It goes round again when a program failed and
the LLM writes a fixed one.

You can also put code mode into a larger graph of your own. `subgraphWithCodeMode(codeMode, name)` is the loop above as
a subgraph, a smaller graph used as one node of a bigger one. [`examples/banking`](../examples/banking) routes each
request to one of two such subgraphs:

```mermaid
flowchart TD
    start((start)) --> classify["classify<br/>the LLM labels the request,<br/>no tools"]
    classify -->|"edge: the request is a transfer"| transfer
    classify -->|"edge: the request is an analysis"| analysis
    subgraph transfer["transfer subgraph, tool run_transfer_code"]
        t["programs may call getContacts,<br/>getBalance, sendMoney"]
    end
    subgraph analysis["analysis subgraph, tool run_analysis_code"]
        a["programs may call the<br/>transaction tools only"]
    end
    transfer --> finish((finish))
    analysis --> finish
```

Each subgraph has its own `CodeModeTool` with its own name and its own tools:

```kotlin
val transfers = CodeModeTool(MoneyTransferTools().asTools() + SendMoneyTool(payments), name = "run_transfer_code")
val analysis = CodeModeTool(TransactionAnalysisTools().asTools(), name = "run_analysis_code")

val transfer by subgraphWithCodeMode(transfers, "transfer")
val analyze by subgraphWithCodeMode(analysis, "analysis")
// ...
toolRegistry = transfers.toolRegistry + analysis.toolRegistry
```

A program written in the analysis subgraph can't send money, because `sendMoney` isn't one of its tools. The edges
out of `classify` decide which subgraph runs. [`examples/custom-subgraph`](../examples/custom-subgraph) shows another
shape: a code-mode research step that passes its program's result straight to two ordinary Koog steps.

## Settings you may need

### Limits

By default a program may run for 10 seconds. Time spent waiting for tools counts, so slow tools need a higher limit.
`CodeModeLimits` sets this and other limits, such as the number of tool calls:

```kotlin
val codeMode = CodeModeTool(
    MathTools().asTools(),
    CodeModeLimits(timeout = 30.seconds, maxToolCalls = 50),
)
```

A program that goes over a limit stops, and the LLM is told which limit it hit. [`examples/guesser`](../examples/guesser)
has a tool that waits for a person to answer. It turns the timeout off and limits the program's computing time
instead.

### Inputs

Say the agent's input is a list of 500 numbers. The LLM would have to copy all of them into its program, which costs
tokens and risks copying mistakes. A `ProgramInput` gives the data to the program directly:

```kotlin
val numbers = ProgramInput<List<Int>>("numbers", "The numbers to add up.") { context ->
    context.agentInput<String>().split(",").map { it.trim().toInt() }
}
val codeMode = CodeModeTool(MathTools().asTools(), inputs = listOf(numbers))
```

The program reads it as `inputs.numbers`:

```js
let total = 0
for (const n of inputs.numbers) total = await tools.add({ a: total, b: n })
return total
```

The lambda runs each time the LLM calls `run_code`, and `run_code`'s description tells the LLM the input exists.
[`examples/tone`](../examples/tone) gives its program the sentences of a document this way.

### Using the program's result in your own nodes

`run_code` returns a `ProgramResult`, which holds the value the program returned or the error that stopped it. In a
graph of your own, a node placed after "run the tool calls" can read that value without asking the LLM to repeat it:

```kotlin
val total by node<ReceivedToolResults, Int> { results ->
    results.programResults().single().decodeValue<Int>()
}
```

`decodeValue` throws if the program failed, and `decodeValueOrNull` returns `null` instead.

When a subgraph's whole job is to produce that value, the typed `subgraphWithCodeMode` does this for you. It turns the
subgraph's input into a task for the LLM, and ends with the value of the first program that decodes as its output type:

```kotlin
val research by subgraphWithCodeMode<String, Research>(codeMode, "research") { topic -> researchTask(topic) }
```

The task should say what the program must return. A program that fails, or returns a value of the wrong shape, goes
back to the LLM to fix. [`examples/custom-subgraph`](../examples/custom-subgraph) uses it to hand search results to
the next subgraph.

## Surviving a crash: durable code mode

### The problem

A program can make many tool calls, and some of them change things, such as charging a card. Suppose a program
charges five customers and the process crashes during the fourth charge:

```mermaid
sequenceDiagram
    participant P as Program
    participant T as chargeCard tool
    P->>T: charge ada
    P->>T: charge grace
    P->>T: charge alan
    P-xT: charge edsger, and the process crashes
    Note over P,T: Running the agent again asks the LLM again,<br/>which writes a new program that charges<br/>ada, grace and alan a second time.
```

Koog can save the agent's progress between nodes, but the whole program runs inside one node. Koog alone can't save
progress in the middle of it.

### The parts

Durable code mode fixes this with a few parts that work together:

| Part | What it is |
|---|---|
| Session | One job the agent is doing, named by an id you choose, such as `invoices-2026-12`. Every retry of the job uses the same session id, and that is how the retry finds the saved progress. |
| Attempt | One try at running a session. The first run is attempt 1, and the run after a crash is attempt 2. Each attempt builds a new agent object. |
| Supervisor | The code that runs a session and starts another attempt when one fails. `LocalSupervisor` retries in the same process. `TemporalSupervisor`, in the `koog-codemode-temporal` module, retries on another machine. |
| Checkpoint | Koog's saved state of the agent graph, written after every node by Koog's `Persistence` feature. It records which node the agent reached and what the LLM said, including the program it wrote. A retry starts from the checkpoint, so it doesn't ask the LLM for a new program. |
| Journal | The list of tool results a program has received, in order. Each result is written to the journal before the program gets it. |
| Replay | Running the same program again on a retry. A call whose result is in the journal gets that result back, and its tool doesn't run. Calls with no recorded result run for real. |
| Call key | An id for one tool call in a program, the same on every attempt. A tool with side effects uses it to notice a repeated call. |
| Snapshot | Optional. A saved copy of the program's memory, so a retry starts from the snapshot instead of replaying the whole journal. It only makes recovery faster. |
| Epoch | A number that goes up with each attempt. If an old attempt is somehow still running, the journal rejects its writes, so only the newest attempt makes progress. |

The stores must outlive the agent object, because each attempt builds a new agent:

```mermaid
flowchart LR
    sup["Supervisor"] -->|"attempt 1, then attempt 2 after a crash"| agent["A new agent<br/>for each attempt"]
    agent -->|"after every node"| cp[("Checkpoint store")]
    agent -->|"every tool result"| j[("Journal store")]
    agent -.->|"from time to time, optional"| s[("Snapshot store")]
```

### What a recovery looks like

```mermaid
sequenceDiagram
    participant S as Supervisor
    participant A1 as Attempt 1
    participant A2 as Attempt 2
    participant CP as Checkpoints
    participant J as Journal
    participant T as chargeCard tool
    S->>A1: run session "invoices"
    A1->>CP: save: the LLM wrote this program
    A1->>T: charge ada, grace, alan
    T-->>A1: receipts 1, 2, 3
    A1->>J: record receipts 1, 2, 3
    A1->>T: charge edsger
    Note over A1: crash before receipt 4 is recorded
    S->>A2: run session "invoices" again
    A2->>CP: load: resume at "run the tool calls"<br/>with the same program
    A2->>J: read receipts 1, 2, 3
    Note over A2: replay: ada, grace and alan get their<br/>recorded receipts, and nobody is charged
    A2->>T: charge edsger, with the same call key as before
    A2->>T: charge barbara
    A2-->>S: the answer
```

### Setting it up

You need storage, the durable feature on the agent, and a supervisor. In one process, with stores kept in memory:

```kotlin
// 1. Storage that outlives each agent object.
val storage = DurableStorage(
    journal = InMemoryJournalStore(),
    checkpoints = InMemoryPersistenceStorageProvider(),
)

// 2. The durable feature, installed on every new agent.
fun durableMathAgent(executor: PromptExecutor, model: LLModel): GraphAIAgent<String, String> {
    val codeMode = CodeModeTool(MathTools().asTools())
    return AIAgent(
        promptExecutor = executor,
        agentConfig = AIAgentConfig(prompt("math") { system("Use run_code.") }, model, 10),
        strategy = codeModeStrategy(codeMode),
        toolRegistry = codeMode.toolRegistry,
        installFeatures = { installDurableCodeMode(storage) },
    )
}

// 3. A supervisor, which builds a new agent for each attempt and runs it with the session id.
val math = SupervisedAgent("math", String.serializer(), String.serializer()) { question, sessionId ->
    durableMathAgent(executor, model).use { it.run(question, sessionId) }
}
val answer = LocalSupervisor().run(math, sessionId = "question-1", input = "What is 2 + 3?")
```

[`examples/journal-memory`](../examples/journal-memory) runs the billing story above: it crashes during the fourth
charge and recovers. In-memory stores are lost when the process exits.

### Tools that must not run twice

Look again at the recovery: edsger's charge runs twice. The first attempt crashed after the tool started but before
its result reached the journal, so the second attempt can't tell whether the charge happened. The tool has to tell.

Every call in a program has a call key, which is the same on every attempt. A tool reads the key and uses an
`IdempotencyStore` to do its work once per key:

```kotlin
class ChargeCard(
    private val idempotency: IdempotencyStore,
    private val charge: suspend (Args) -> String,
) : ToolBase<ChargeCard.Args, String>(
    typeToken<Args>(), typeToken<String>(), "chargeCard", "Charges a customer's card and returns the receipt id.",
) {
    @Serializable
    data class Args(val customer: String, val cents: Int)

    override suspend fun execute(args: Args, metadata: ToolCallMetadata): String {
        val callKey = checkNotNull(CodeModeTool.callKeyOf(metadata)) { "chargeCard runs only in code mode" }
        return idempotency.once(callKey) { charge(args) }
    }
}
```

The first time a key is seen, `once` runs `charge` and records its receipt under the key. When the same key comes
again, `once` returns the recorded receipt and doesn't charge. `InMemoryIdempotencyStore` keeps keys in the process.
Across machines, implement `IdempotencyStore` on the same database the payment is written to.

A tool must extend `ToolBase` to read the key, because Koog passes the call's metadata only to `ToolBase.execute`.
[`examples/banking`](../examples/banking) sends money this way.

### Across machines

To recover on another machine, every machine needs the same stores, and something must notice a dead machine:

```mermaid
flowchart LR
    app["Your service"] -->|"TemporalSupervisor.run(session)"| temporal["Temporal server"]
    temporal -->|"attempt 1"| a["Worker A"]
    temporal -.->|"attempt 2, when A stops responding"| b["Worker B"]
    a --> db[("PostgreSQL:<br/>journals, snapshots, checkpoints")]
    b --> db
```

The `koog-codemode-jdbc` module keeps journals and snapshots in PostgreSQL, and Koog's
`PostgresPersistenceStorageProvider` keeps checkpoints there too. The `koog-codemode-temporal` module's
`TemporalSupervisor` runs each session on [Temporal](https://temporal.io), which moves it to another worker when a
worker stops responding. [`examples/journal-postgres`](../examples/journal-postgres) recovers a session in a second
process, and [`examples/durable`](../examples/durable) fails over between two Temporal workers.

## Testing without an LLM

The library's test fixtures make Koog's mock LLM answer with a program. Your test then runs a real program against
your real tools, with no network:

```kotlin
// build.gradle.kts
testImplementation(testFixtures("dev.alessandrojcm:koog-codemode:0.1.0"))
```

```kotlin
@Test
fun `adds and multiplies`() = runTest {
    val executor = getMockExecutor {
        mockLLMProgram("return tools.multiply({ a: await tools.add({ a: 2, b: 3 }), b: 9 })") onRequestEquals
            "What is (2 + 3) * 9?"
        mockLLMAnswer("45").asDefaultResponse
    }
    assertEquals("45", mathAgent(executor, OpenAIModels.Chat.GPT4o).run("What is (2 + 3) * 9?"))
}
```

The mock ignores the model. A test of durable code mode must also pass `toolCallId = "call-1"` to `mockLLMProgram`,
because durable code mode identifies each program by the id of the LLM's `run_code` call. Every example has tests
like this.

## Where to go next

- [`examples/README.md`](../examples/README.md) lists every example and how to run it.
- The [README](../README.md) covers every behaviour in detail: error messages, all the limits, tracing, and cleaning
  up after a supervisor gives up.
- `mise run docs` builds the API reference in `kotlin/build/dokka/html`.
- [GLOSSARY.md](../../GLOSSARY.md) defines the project's terms precisely.
