# Code mode on the BEAM (spike)

The code mode runtime of `ffi/rust` as an Erlang NIF, and durable program runs on top of it: when the process or the
node that owns a run dies, another one finishes it. A spike to see whether that fits, not a library.

```
mise run elixir:check         # format, clippy, tests (starts PostgreSQL in Docker)
mise run elixir:demo kill     # two BEAM nodes; kill -9 the one that owns the run
mise run elixir:demo split    # cut the two off from each other; both stay alive
mise run elixir:down          # remove the database
```

Erlang and Elixir come from the tasks, so the rest of the repository doesn't need them.

## How it works

- `native/codemode_nif` depends on `ffi/rust` as it is. `start` gives the run an OS thread and returns; tool calls,
  snapshots and the outcome are messages to the process that started it, which answers calls with `reply`. The NIF
  monitors that process and aborts the run when it dies.
- `Codemode.run/3` runs a program from the calling process, with no database.
- `Codemode.Durable` journals to PostgreSQL with the semantics of ADRs 0001 and 0003. `Durable.Run` is a GenServer whose
  start *is* recovery: claim the journal at the next epoch, start from the latest snapshot, answer calls from the
  journal, run the rest.
- A supervisor restarts it after a crash on the same node. `Durable.Recovery` takes over the runs of nodes that leave
  the cluster.

OTP decides when to try again and where. The journal decides what is true: its epoch check is what stops a node that
was only cut off, and is still running the program, from writing.

## What it showed

Measured on a 10-core Apple silicon laptop, everything local; rough numbers, not a benchmark.

| | |
|---|---|
| Empty program | 27 µs |
| Tool call, one after another | 9 µs |
| 5,000 tool calls in one `Promise.all` | 17 ms |
| 1,000 runs at once, each waiting on a 200 ms tool | 218 ms |
| Durable tool call (one PostgreSQL insert) | 0.76 ms |

- **Programs can crowd out the BEAM.** They never run on a scheduler, but their threads compete with the schedulers' for
  cores. With 8 of 10 cores computing, a 10 ms sleep stayed at about 11 ms; with all 10, some took 300 to 900 ms. A real
  version needs a cap on programs computing at once (not on runs: waiting ones cost no CPU), or a lower thread priority.
- **A call in flight at a crash is made again.** In the demo invoice 4 is attempted on both nodes and charged once, only
  because the tool dedupes on `call_key`.

## Not done

- A native crash (as opposed to a panic) still takes the node down. Infinite loops, recursion, runaway memory and deep
  nesting are tested and only fail the program.
- One OS thread per run.
- Results are journaled one insert at a time, by the run's process.
- A run whose process crashes every time is retried without limit, up to the supervisor's restart intensity.
- Recovered runs all go to whichever node claims them first; nothing spreads them out.
- Code upgrades: a program's tools are found by module name, and changes to them aren't detected.
- The tables are the spike's own, not those of the Kotlin `jdbc` module.
- Hot reloading the NIF, precompiled binaries, CI, and any platform but macOS on Apple silicon.
