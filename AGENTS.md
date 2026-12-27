# Agent Notes

Code mode for LLM agents: a JavaScript program written by the LLM runs in psychoscript (Rust, in `rust/`) and calls the
agent's tools. `kotlin/` is the implementation for Koog, behind UniFFI; `elixir/` the one for the BEAM, behind a
Rustler NIF; `odin/` the one for Odin, behind a C ABI. Unless it says otherwise, what follows is about Kotlin.

## Workflow

- All tooling (JDK, Gradle, Rust, ktlint) comes from `mise.toml`. Run Gradle through `mise run <task>` or `mise x --
  gradle ...` in `kotlin/`. The Gradle wrapper and `rust/rust-toolchain.toml` are there for people without mise. When
  you change a pinned version, update it in both places; CI checks the route without mise on Windows.
- `mise run check` is the gate: ktlint, compilation with warnings as errors, detekt with type resolution, and the
  tests. It must pass before work is reported done.
- Fix lint findings in the code. Detekt bans `@Suppress`. If a rule is wrong for this project, change
  `kotlin/config/detekt/detekt.yml` and add a comment explaining why.
- The library and its adapter modules (`jdbc`, `temporal`, `opentelemetry`) use `explicitApi()`; everything public is
  API for other builds.

## Elixir

- `mise run elixir:check` is the gate for `elixir/`, separate from `mise run check` because it needs Docker for
  PostgreSQL and Redis. Erlang and Elixir are pinned in `elixir/mise.toml`: run Mix as `mise x -- mix ...` in `elixir/`.
- A change in `rust/` must pass every gate, `mise run odin:check` included: the crates in `elixir/native/codemode_nif` and
  `odin/native/codemode_c` depend on that crate by path.
- The three implementations share the journal's tables, the result JSON and the texts the LLM reads. Change those in all.
  The Redis examples of Elixir and Odin load the Lua scripts of Kotlin's `journal-redis`.

## Native library

- `kotlin/ffi/` generates its Kotlin bindings from `rust/` at build time. They are generated code: don't edit them, and
  keep detekt and warnings-as-errors off that module.
- Use UniFFI's JNI backend, not JNA. Under JNA, concurrent async callbacks corrupt `RustBuffer`s
  (mozilla/uniffi-rs#2624), and a program's `Promise.all` of tool calls triggers that.
- The build replaces the bindings' `System.loadLibrary` call with `NativeLibrary.load()`, which loads the library
  bundled in the JAR. After a UniFFI upgrade, `generateBindings` fails if that call has changed.

## Examples

- The examples under `kotlin/examples/` build and test with the library under `check`. Their tests use Koog's
  `getMockExecutor` and never call an LLM. Only the `mise` tasks that run through `fnox exec` reach the network (for
  example `calculator`, `tone`, `banking`, `journal-memory --live`); they load `OPENCODE_KEY` from the keychain.
- Talk to OpenCode Go through `OpenCodeGo` in `kotlin/examples/support`, which uses Koog's `OpenAILLMClient` on Go's
  Chat Completions endpoint, or its Responses endpoint for models Go serves only there. Koog's `DeepSeekLLMClient` fails
  on Chat Completions because Go's responses omit the `system_fingerprint` field it requires.
- Go requires a custom `User-Agent` and a stable `x-opencode-session` header per conversation; `OpenCodeGo.executor`
  sends both.
- Run live examples you start yourself with `OPENCODE_GO_MODEL=subq-savant-1.4-free`: it is free and draws nothing
  from the shared allowance that the examples' default models (`hy4-flash`, `deepseek-v4.1-flash`) use. Go's free
  Chat Completions models (`beam-contributor`, `iceman-contributor-free`) reject requests unless the account allows
  providers that train on request data; don't change that setting. In tool-calling mode, `calculator:compare` takes
  up to 10 minutes per run. List models and prices with `curl https://opencode.ai/inference/go/v1/models`.

## Koog

- Koog's API changes between releases. Check signatures against the sources jar of the version in
  `kotlin/gradle/libs.versions.toml` rather than trusting examples.
- A program's tool calls must go through `AIAgentEnvironment.executeTool`, so that Koog's features and OpenTelemetry
  see them. Don't call tools directly.
