# koog-codemode

Code mode for LLM agents. Instead of making one tool call per step, the LLM writes a single JavaScript program that
calls the agent's tools. The program runs in [psychoscript](https://crates.io/crates/psychoscript), a confined
interpreter with no file system, network, processes or timers. A native library, written in Rust, wraps psychoscript,
and each language's implementation is built on that library.

| Directory                    | What it holds                                                                             |
|------------------------------|-------------------------------------------------------------------------------------------|
| [`kotlin/`](kotlin)          | the Kotlin library, for [Koog](https://github.com/JetBrains/koog) agents: a Gradle build with its adapters and examples |
| [`rust/`](rust)              | the native library that the implementations share                                          |
| [`tear/`](tear)              | property and model tests of the native library and of the Kotlin journal stores           |
| [`docs/adr/`](docs/adr)      | the design decisions and their trade-offs                                                 |
| [`GLOSSARY.md`](GLOSSARY.md) | the project's terms                                                                       |

## Documentation

- **Kotlin:** the [guide](kotlin/docs/guide.md) explains code mode from the start, the
  [README](kotlin/README.md) is the detailed reference, and the [examples](kotlin/examples/README.md) are complete
  agents.

## Build

Install [mise](https://mise.jdx.dev), then run:

```sh
mise install
mise run check
```

`mise run check` is the gate: format checks, compilation, linting and tests. `mise tasks` lists the other tasks. To
build the Kotlin library without mise, see [its README](kotlin/README.md#build).
