# Code mode for Elixir

Code mode for LLM agents on the BEAM. Instead of making one tool call per step, the LLM writes a single JavaScript
program that calls your tools. The program runs in [psychoscript](https://crates.io/crates/psychoscript), a confined
interpreter with no file system, network, processes or timers, through a NIF around the [native library](../rust) that
the [Kotlin implementation](../kotlin) uses too.

```elixir
plus =
  Codemode.Tool.new("plus", "Adds two numbers.",
    params: [a: :number, b: :number],
    result: :number,
    run: fn %{"a" => a, "b" => b} -> a + b end
  )

code_mode = Codemode.new([plus])

# What to give the LLM: a name, a description that lists the tools as TypeScript signatures, and JSON Schema parameters.
Codemode.definition(code_mode)

# What to do when it calls that tool, and what to send back.
{:ok, result} = Codemode.run(code_mode, "return tools.plus({ a: 1, b: await tools.plus({ a: 2, b: 3 }) })")
Codemode.Result.render(result)
#=> "6"
```

A program that fails is a result as well: the LLM reads the error, the limit it hit, and which tool calls completed.
`{:error, exception}` is a run that couldn't go on, which the LLM must not read. `run!` raises it instead.
Each module's documentation is the reference; `mix docs` renders it.

## Install

It isn't on Hex. Depend on the repository; the NIF compiles from source, which needs the Rust version in
[`rust/rust-toolchain.toml`](../rust/rust-toolchain.toml).

```elixir
{:codemode, git: "https://github.com/alessandrojcm/koog-codemode.git", subdir: "elixir"},
{:postgrex, "~> 0.23.1"},         # for the PostgreSQL stores and the cluster supervisor
{:opentelemetry_api, "~> 1.5"}    # for spans
```

If your `cargo` comes from mise, the build stops at this repository's `mise.toml` until you trust it: `mise trust
deps/codemode/mise.toml`.

It needs Elixir 1.20. There is no application to configure: you start the stores and supervisors you use in your own
supervision tree.

## What there is

| Module | What it does |
|---|---|
| `Codemode`, `Codemode.Tool`, `Codemode.Type` | Programs, the tools they call, and those tools' types |
| `Codemode.Limits` | Time, steps, memory, tool calls, and tool calls at once. By default only a 10-second timeout |
| `Codemode.Input` | Values a program reads as `inputs.<name>`, instead of the LLM copying them into it |
| `Codemode.Result` | How a program ended; `fetch_value/2` checks its value against a type |
| `Codemode.Session` | An agent's loop, which works with any LLM API, with typed output and checkpoints |
| `Codemode.Durable` | A journal for each program, so that a crash doesn't repeat its tool calls; snapshots shorten the replay |
| `Codemode.Durable.Runs` | Lists, abandons and deletes durable runs |
| `Codemode.Durable.IdempotencyStore` | Applies a tool's side effect once per call key |
| `Codemode.Supervision.Local`, `.Cluster` | Run a session again when it crashes, on this node, or on any node that shares a PostgreSQL |
| `Codemode.Telemetry`, `Codemode.OpenTelemetry` | `:telemetry` events, and spans made from them |
| `Codemode.Testing.*` | A scripted LLM, and the contracts of the stores and supervisors as tests for your own |

## Surviving a crash

A durable session needs three things: a journal for its programs, checkpoints for its conversation, and a supervisor
that notices when its process or node dies.

```elixir
alias Codemode.Durable.{Postgres, PostgresJournalStore, PostgresSnapshotStore}

session =
  Codemode.Session.new(code_mode,
    chat: &MyApp.LLM.chat/1,
    durable:
      Codemode.Durable.new(
        journal: PostgresJournalStore.new(MyApp.DB),
        snapshots: PostgresSnapshotStore.new(MyApp.DB)
      ),
    checkpoints: Codemode.Session.PostgresCheckpointStore.new(MyApp.DB)
  )

billing = %Codemode.Supervision.SupervisedAgent{
  name: "billing",
  run: fn input, attempt ->
    Codemode.Session.run!(session, input, attempt)
  end
}

# In the supervision tree of every node. Create the tables first, with Postgres.create!/2 or Postgres.ddl/1.
children = [
  {Postgrex, name: MyApp.DB, hostname: "db"},
  {Codemode.Supervision.Cluster, name: MyApp.Sessions, conn: MyApp.DB, agents: [billing]}
]

{:ok, answer} = Codemode.Supervision.Cluster.run(MyApp.Sessions, billing, "order-42", "Bill the open invoices.")
```

If the node running `order-42` dies, another takes the session as its next attempt. The conversation goes on from its
checkpoint, and the unfinished program replays its journal: finished calls get their recorded results without running.
If the nodes only lost sight of each other, the old attempt may still be running. The journal and the checkpoint then
refuse its writes, since the new attempt has a higher epoch.

**A call that was in flight is made again**, with the same call key. A tool with side effects has to dedupe on it; see
`Codemode.Durable.IdempotencyStore`.

## Examples

The LLM in them is scripted, so they need no network. The durability ones are the same in
[Kotlin](../kotlin/examples/README.md) and [Odin](../odin/README.md#examples).

| Command | What it shows |
|---|---|
| `mise run elixir:journal-memory` | An agent crashes after charging a customer, and is run again on the same node. `--tool-calling` is the same without code mode: it charges four customers twice |
| `mise run elixir:journal-postgres A`, then `B` | OS process A dies in the middle of a program, and B, which you start, finishes it from PostgreSQL |
| `mise run elixir:journal-redis` | Stores of your own, in Redis: [`examples/support/redis_journal_store.ex`](examples/support/redis_journal_store.ex) |
| `mise run elixir:demo kill` | Two nodes: the one that runs the session is killed, and the other takes over by itself. `split` cuts them off from each other instead |
| `mise run elixir:calculator` | A live agent on OpenCode Go, which needs a key |

`elixir:demo kill` prints:

```
==> codemode_a@127.0.0.1 runs attempt 1; charge 4 is in flight, 3 results are journaled
==> kill -9 26904 (codemode_a@127.0.0.1)
==> codemode_b@127.0.0.1 sees the session end 1012 ms later: %{"receipts" => [...], "total" => 2100}
==> charge ran: #1 on codemode_a, #2 on codemode_a, #3 on codemode_a, #4 on codemode_a, #4 on codemode_b, #5 on codemode_b, #6 on codemode_b
==> 7 attempts, 6 charges
```

## Compared with the Kotlin implementation

Programs, limits, error texts, journals and their guarantees are the same. What surrounds them is each platform's own:

| Kotlin | Elixir |
|---|---|
| Koog tools, their types from serializers | `Codemode.Tool`, its types written as data (`Codemode.Type`) |
| Koog's agent graph, and the code-mode subgraph with a typed result | `Codemode.Session`, with `:output` |
| Koog's `Persistence` | `Codemode.Session.CheckpointStore` |
| JDBC stores | `Postgrex` stores, over the same tables |
| `LocalSupervisor` | `Codemode.Supervision.Local` |
| Temporal | `Codemode.Supervision.Cluster`: leases in PostgreSQL, no other service |
| Koog's OpenTelemetry feature | `Codemode.OpenTelemetry` |

Kotlin's `DurableRuns` reads the journals this library writes, but a run can only be continued by the language that
started it: its program hash covers the tools' types, which the two describe differently.

## Limitations

- **Programs can crowd out the BEAM.** They run in OS threads of their own, never on a scheduler, but those compete with
  the schedulers for cores. On a 10-core laptop with 8 programs computing, a 10 ms sleep still took about 11 ms; with
  10, some took 300 to 900 ms. Waiting for tools costs no CPU. On a node that must stay responsive, bound how many
  programs run at once, and set `:slice`.
- A crash in the native code, as opposed to a panic, takes the node down.
- There are no precompiled NIFs. CI builds it on Linux; it was developed on macOS.

## Develop

[mise](https://mise.jdx.dev) installs everything; the tests' PostgreSQL and Redis run in Docker.

| Command | What it does |
|---|---|
| `mise run elixir:check` | The gate: format check, compile, lint, tests |
| `mise run elixir:precommit` | The same as `mix precommit`, which also formats |
| `mise run elixir:lint` | `hex.audit`, Credo with ExSlop, the architecture rules in `.reach.exs`, and the NIF's `fmt` and `clippy` |
| `mise run elixir:down` | Removes the databases |
