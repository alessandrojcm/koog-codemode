# Code mode for Odin

Code mode for LLM agents in Odin. Instead of making one tool call per step, the LLM writes a single JavaScript program
that calls your tools. The program runs in [psychoscript](https://crates.io/crates/psychoscript), a confined interpreter
with no file system, network, processes or timers, in the [native library](../rust) that the [Kotlin](../kotlin) and
[Elixir](../elixir) libraries use too.

```odin
package main

import "core:fmt"
import "koog-codemode/odin/codemode"

Pair :: struct {
	a: f64 `about:"The first number."`,
	b: f64,
}

plus :: proc(args: Pair, call: codemode.Program_Call) -> (sum: f64, err: codemode.Tool_Error) {
	return args.a + args.b, nil
}

main :: proc() {
	mode := codemode.Code_Mode {
		tools = {codemode.tool("plus", "Adds two numbers.", plus)},
	}

	// What to give the LLM: a name, a description that lists the tools as TypeScript signatures, and JSON Schema parameters.
	definition := codemode.definition(mode)
	defer codemode.destroy_definition(definition)

	// What to do when it calls that tool, and what to send back.
	result, err := codemode.run(mode, "return tools.plus({ a: 1, b: await tools.plus({ a: 2, b: 3 }) })")
	defer codemode.destroy_result(result)
	assert(err == nil)
	fmt.println(codemode.render(result, context.temp_allocator)) // 6
}
```

A tool is an ordinary procedure: what the LLM reads about it, and what its arguments are checked against, come from its
struct. A program that fails is a result as well: the LLM reads the error, the limit it hit, and which tool calls
completed. An `Error` is what the LLM must not read, such as a journal that can't be written. Its message is in the
temporary allocator; `clone_error` keeps it.

A tool that needs more than its arguments is made with a pointer, which it gets first:

```odin
charge :: proc(ledger: ^Ledger, invoice: Invoice, call: codemode.Program_Call) -> (Receipt, codemode.Tool_Error) {
	return codemode.once(ledger.applied, call.key, invoice, apply_charge)
}

codemode.tool("charge", "Charges a customer.", &ledger, charge)
```

## What there is

| Where | What it does |
|---|---|
| `Code_Mode`, `tool`, `run` | Programs and the tools they call, each call on a thread of its own |
| `Limits` | Time, steps, memory, tool calls, and tool calls at once. By default only a 10-second timeout |
| `input` | Values a program reads as `inputs.<name>`, instead of the LLM copying them into it |
| `Result`, `render`, `decode_value` | How a program ended, as the LLM reads it, and as a value of your type |
| `Agent`, `run_agent`, `run_agent_as` | A small agent loop that works with any LLM API, with typed output and checkpoints |
| `Durable` | A journal for each program, so that a crash doesn't repeat its tool calls; snapshots shorten the replay |
| `list_runs`, `abandon`, `delete_run` | Manage durable runs |
| `once` | Applies a tool's side effect once per call key |
| `supervised`, `supervise`, `supervise_as` | An agent a supervisor can run, and running a session of it, for its JSON or a value of your type |
| `Local_Supervisor` | Runs a session again when it fails, in this process |
| `Observer` | Is told of programs, tool calls and durable runs |
| package [`postgres`](postgres) | The stores in PostgreSQL, and `Cluster`, a supervisor across machines. It links libpq |
| package [`opentelemetry`](opentelemetry) | Spans, sent to a collector as OTLP/JSON over HTTP |
| package [`contract`](contract) | A scripted LLM, and the contracts of the stores and supervisors as tests for your own |
| `create`, `execute`, `execute_durable` | The runtime alone, for a host that does the rest itself |

Stores and supervisors are structs of procedures, so your own is a value you fill in. `Memory_Store` has all of the
stores in this process's memory.

## Surviving a crash

A durable session needs three things: a journal for its programs, checkpoints for its conversation, and a supervisor
that notices when its process dies.

```odin
db := postgres.Database{conninfo = "host=db dbname=app"}
postgres.create_tables(&db)

agent := codemode.Agent {
	mode        = mode,
	chat        = my_llm,
	durable     = codemode.Durable{journal = postgres.journal_store(&db), snapshots = postgres.snapshot_store(&db)},
	checkpoints = postgres.checkpoint_store(&db),
}
billing := codemode.supervised("billing", &agent, proc(
	agent: ^codemode.Agent,
	input: string,
	attempt: codemode.Attempt,
) -> (string, codemode.Error) {
	return codemode.run_agent(agent^, input, attempt, context.temp_allocator)
})

// In every process that may run its sessions.
cluster := postgres.Cluster{db = &db, agents = {billing}}
postgres.start(&cluster)
supervisor := postgres.cluster_supervisor(&cluster)
answer, err := codemode.supervise_as(string, supervisor, billing, "order-42", string("Bill the open invoices."))
```

If the process running `order-42` dies, its lease runs out and another takes the session as its next attempt. The
conversation goes on from its checkpoint, and the unfinished program replays its journal: finished calls get their
recorded results without running. If the process was only cut off, its old attempt may still be running. The journal and
the checkpoint then refuse its writes, since the new attempt has a higher epoch.

**A call that was in flight is made again**, with the same call key. A tool with side effects has to dedupe on it; see
`once`.

## Examples

The LLM in them is scripted, so they need no network. The durability ones are the same in
[Kotlin](../kotlin/examples/README.md) and [Elixir](../elixir/README.md#examples).

| Command | What it shows |
|---|---|
| `mise run odin:calculator` | The runtime alone: calls that run at the same time |
| `mise run odin:journal-memory` | An agent crashes after charging a customer, and is run again in the same process. `--tool-calling` is the same without code mode: it charges four customers twice |
| `mise run odin:journal-postgres A`, then `B` | Process A dies in the middle of a program, and B, which you start, finishes it from PostgreSQL |
| `mise run odin:journal-redis` | Stores of your own, in Redis |
| `mise run odin:durable kill` | Two processes: the one that runs the session is killed, and the other takes over by itself. `pause` stops it for a while instead, and the journal refuses what it writes afterwards |

```
==> charge 4 is in flight on node-a, 3 results are journaled
==> kill node-a (process 80695)
==> node-b runs attempt 2
==> the session ended 2.6 s later: Bill{total = 2100, receipts = ["receipt #1 from node-b", "receipt #2 from node-b"]}
==> charge ran: #1 on node-a, #2 on node-a, #3 on node-a, #4 on node-a, #4 on node-b, #5 on node-b, #6 on node-b
==> 7 attempts to charge, 6 charges
```

## Compared with the other libraries

Programs, limits, error texts, journals and their guarantees are the same, and so are the tables in PostgreSQL. A run can
only be continued by the language that started it: its program hash covers the tools' types, which each describes in its
own way. What is Odin's own:

- **Threads can't be killed.** A tool that is no longer needed is told so (`cancelled`), and `run` returns only once its
  tools have. The timeout still ends the program on time, but a tool that never returns holds up `run`.
- **`Cluster` notices a dead process only by its lease**, 10 seconds by default. Elixir's nodes also see each other die.
- **`opentelemetry` is a small exporter**, since Odin has no OpenTelemetry SDK. It has no TLS, and sends when you call
  `flush`.
- **Whole `f64`s that tools return are written as `3.0`**, as `core:encoding/json` does. A program reads the same number.

## Build

With [mise](https://mise.jdx.dev), from the repository's root:

```sh
mise run odin:native   # the static library that `codemode` links; build it before using the package
mise run odin:check    # the gate: format check, lint and tests. It needs Docker, for PostgreSQL and Redis, and libpq
mise run odin:down     # removes the databases
```

The package links `native/codemode_c/target/release/libcodemode_c.a` by its place in this repository, so use it from a
checkout. `postgres` links the system's libpq. Homebrew keeps that out of the linker's path:
`-extra-linker-flags:"-L$(brew --prefix libpq)/lib"`. [`build.sh`](build.sh) looks for it there, or in `LIBPQ_DIR`.

It is tested on macOS on Apple silicon. Linux has its link settings but hasn't been tried, and Windows isn't supported.
CI doesn't run its gate.

## Layout

- `codemode/`: the library. `foreign.odin` declares the C ABI, and `codemode.odin` and `durable.odin` are the runtime.
- `postgres/`, `opentelemetry/`, `contract/`: the packages above.
- `internal/`: what those packages share.
- `native/codemode_c/`: the C ABI, a Rust crate over `rust/`. Its `repr(C)` types and `foreign.odin` must match.
- `tests/`, `examples/`
