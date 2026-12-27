# Code mode for Odin

Odin bindings of the native library in [`rust/`](../rust): run a JavaScript program, usually written by an LLM, confined
in psychoscript, and answer the tool calls it makes.

They bind the runtime and no more. Unlike the [Kotlin](../kotlin) and [Elixir](../elixir) libraries, they have no agent
loop, no tool descriptions for the LLM, and no journal stores: those are the host program's.

## Use

```odin
import "core:encoding/json"
import "core:fmt"
import "koog-codemode/odin/codemode"

on_call :: proc(_: rawptr, call: codemode.Call) {
	args: struct { a, b: f64 }
	if json.unmarshal_string(call.args_json, &args, allocator = context.temp_allocator) != nil {
		codemode.reply_error(call, "add takes two numbers")
		return
	}
	codemode.reply(call, args.a + args.b)
}

main :: proc() {
	runtime := codemode.create({"add"}, {call = on_call})
	defer codemode.destroy(runtime)

	outcome := codemode.execute(runtime, `return await tools.add({ a: 1, b: 2 })`)
	defer codemode.destroy_outcome(outcome)

	if error, failed := outcome.error.?; failed {
		fmt.eprintln(error.kind, error.message)
	} else {
		fmt.println(outcome.value_json) // 3
	}
}
```

- **`execute` blocks** until the program ends, and calls the host on the same thread with the same `context`.
- **Answer every call exactly once**, with `reply` (any value `core:encoding/json` can marshal), `reply_json` or
  `reply_error`. A `Call` is a small value whose strings live until it is answered.
- **For calls that run at the same time**, return from the callback and answer later from another thread, as
  [`examples/calculator`](examples/calculator/main.odin) does. Calls answered inside the callback run one by one, even
  under `Promise.all`.
- **Limits** default to a 10-second timeout, time spent waiting for tools included. `codemode.Limits{}` has none.
- **`abort`** ends a run from another thread. The runtime can't run anything after it.
- **`execute_durable`** runs a program whose results the host journals, takes snapshots, and resumes from one. See
  [`codemode/durable.odin`](codemode/durable.odin), and [ADR 0001](../docs/adr/0001-durable-code-mode-journal-and-replay.md)
  and [0003](../docs/adr/0003-snapshots-are-a-replay-accelerator.md) for the design.

## Build

With [mise](https://mise.jdx.dev), from the repository's root:

```sh
mise run odin:native      # the static library the package links; build it before using the package
mise run odin:check       # the gate: format check, lint and tests
mise run odin:calculator  # the example
```

The package links `native/codemode_c/target/release/libcodemode_c.a` by its place in this repository, so use it from a
checkout. The programs it is linked into need no other file.

It is tested on macOS on Apple silicon. Linux has its link settings but hasn't been tried, and Windows isn't supported.

## Layout

- `codemode/`: the package. `foreign.odin` declares the C ABI, the other files are the API.
- `native/codemode_c/`: that C ABI, a Rust crate over `rust/`. Its `repr(C)` types and `foreign.odin` must match.
- `tests/`, `examples/`
