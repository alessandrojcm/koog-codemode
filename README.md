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
followed by anything it wrote with `console.log`. `CodeModeTool(tools, timeout)` limits the program's own computing
time, 10 seconds by default; time spent waiting for tools doesn't count.

Telling the LLM in the system prompt to do all of its work in one program for `run_code` helps.

Each program call appears as its own tool event and `execute_tool <name>` span, in the same node as the `run_code`
call, not nested under it.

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
}
```

The build compiles the native library with cargo for the machine it runs on, so the consuming build needs Rust too (see
[Build](#build)). Pass `--enable-native-access=ALL-UNNAMED` to the JVM to silence the JDK's warning about JNI.

The JAR contains the native library only for the platform it was built on. To use a JAR on another platform, point the
system property `koog.codemode.library` at a `koog_codemode` library built for that platform.

## Layout

- `src/`: the Koog API.
- `examples/calculator`: the calculator example.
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
