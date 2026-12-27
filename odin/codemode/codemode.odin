/*
Code mode for LLM agents: the LLM writes a JavaScript program that calls the agent's tools, instead of making one tool
call per step. The program runs confined in psychoscript, with no file system, network, processes or timers. Its only way
out is `await tools.<name>({ ...args })`.

	Pair :: struct { a, b: f64 }

	plus :: proc(args: Pair, call: codemode.Program_Call) -> (sum: f64, err: codemode.Tool_Error) {
		return args.a + args.b, nil
	}

	mode := codemode.Code_Mode{tools = {codemode.tool("plus", "Adds two numbers.", plus)}}
	definition := codemode.definition(mode) // for the LLM
	result, err := codemode.run(mode, `return tools.plus({ a: 1, b: 2 })`)
	text := codemode.render(result) // for the LLM

`Agent` is a loop around that, `Durable` lets a program survive a crash, and a `Supervisor` runs a session again.

This file and durable.odin are the runtime underneath, koog-codemode's native library (rust/), for a host that does the
rest itself: `create`, `execute`, and a `Host` that answers each `Call`.
*/
package codemode

import "base:runtime"
import "core:encoding/json"
import "core:fmt"
import "core:strings"
import "core:time"

// A confined runtime, whose programs see one global, `tools`, with a function per tool name.
Runtime :: struct {
	raw:       ^Raw_Runtime,
	host:      Host,
	allocator: runtime.Allocator,
}

// The host side of `tools.<name>(args)`.
Host :: struct {
	// Starts a tool call, which must be answered exactly once, with `reply`, `reply_json` or `reply_error`: before `call`
	// returns, or later from any thread, so that calls a program makes together (`Promise.all`) run at the same time.
	// The run waits for calls that aren't answered, until its timeout.
	//
	// It is called inside `execute`, on the same thread and with the same `context`.
	call: proc(data: rawptr, call: Call),
	data: rawptr,
}

// One tool call. Its strings are valid until it is answered.
Call :: struct {
	// `<run id>:<call index>`, counting the run's calls in the order the program makes them.
	key:       string,
	name:      string,
	// The JSON object the program passed. In a durable run it may be other JSON, when the program passed something else:
	// then don't run the tool, only journal the call as failed and answer with its `seq`. The program sees a `TypeError`.
	args_json: string,
	handle:    ^Raw_Call,
}

Clock :: enum u32 {
	// Wall-clock time from the run's start, time spent waiting for tool calls included.
	Wall,
	// The CPU time of the program. Waits count on the wall clock instead, up to ten times the limit.
	Thread_CPU,
}

// What a run may use; 0 is no limit. Going over one ends the run with the error kind given here.
Limits :: struct {
	// How long the run takes, counted by `clock`: `TimeoutExceeded`.
	timeout:        time.Duration,
	clock:          Clock,
	// How long the program computes between two tool results: `SliceExceeded`.
	slice:          time.Duration,
	// Interpreter steps, which don't depend on the machine: `StepExceeded`.
	max_steps:      u64,
	// The bytes the program's heap holds: `MemoryLimitExceeded`.
	max_heap_bytes: u64,
	// Tool calls. One past it throws `ToolCallLimitExceeded` in the program without reaching the host.
	max_tool_calls: u64,
	// Tool calls running at once; further ones wait. Only `run` keeps it: with `execute`, it is the host's to keep.
	max_concurrent_tool_calls: int,
}

// The timeout Kotlin's `CodeModeTool` has by default.
DEFAULT_LIMITS :: Limits {
	timeout = 10 * time.Second,
}

// Rounded up, because 0 is no limit.
@(private)
milliseconds :: proc(d: time.Duration) -> u64 {
	return u64((max(d, 0) + time.Millisecond - 1) / time.Millisecond)
}

// What makes a run repeatable: the seed of `Math.random` and `crypto`, and the instant `Date.now` always reads.
Determinism :: struct {
	seed:           u64,
	start_epoch_ms: i64,
}

Program_Error :: struct {
	// Such as `ParseError`, `ExecutionFailure`, `TimeoutExceeded`, `Aborted` or, in a durable run, `ReplayDiverged`.
	kind:    string,
	message: string,
}

// How a program ended. Free it with `destroy_outcome`.
Outcome :: struct {
	// The program's value as JSON, `undefined` as `null`. Empty if it failed.
	value_json: string,
	// Nil if the program completed.
	error:      Maybe(Program_Error),
	// What it wrote with `console.log`.
	logs:       []string,
}

// Makes a runtime; free it with `destroy`. `tool_names` is only read during the call. With `determinism`, make a runtime
// per run, since runs share the random stream.
create :: proc(
	tool_names: []string,
	host: Host,
	limits := DEFAULT_LIMITS,
	determinism: Maybe(Determinism) = nil,
	allocator := context.allocator,
) -> ^Runtime {
	assert(host.call != nil, "a code mode host needs a `call` procedure")
	r := new(Runtime, allocator)
	r.host = host
	r.allocator = allocator
	determinism := determinism
	options := Raw_Runtime_Options {
		tool_names = tool_names,
		on_call = on_call,
		data = r,
		limits = {
			timeout_ms = milliseconds(limits.timeout),
			clock = u32(limits.clock),
			slice_ms = milliseconds(limits.slice),
			max_steps = limits.max_steps,
			max_heap_bytes = limits.max_heap_bytes,
			max_tool_calls = limits.max_tool_calls,
		},
	}
	if seed, ok := &determinism.?; ok {
		options.determinism = seed
	}
	r.raw = runtime_new(&options)
	return r
}

// Frees a runtime that has no run in progress. Calls not answered yet can still be, and must be, to free them.
destroy :: proc(r: ^Runtime) {
	runtime_free(r.raw)
	free(r, r.allocator)
}

// Runs `code` until it ends, blocking this thread. Top-level `await` and `return` are allowed. `run_id` starts the run's
// call keys; empty is a random one. `bindings_json`, a JSON object, binds each of its entries as a read-only global.
//
// A runtime can run several programs at once, on different threads, and a tool can run a program of its own.
execute :: proc(r: ^Runtime, code: string, run_id := "", bindings_json := "", allocator := context.allocator) -> Outcome {
	frame := Running{context, running}
	running = &frame
	defer running = frame.outer
	run := Raw_Run{code, run_id, bindings_json}
	raw := raw_execute(r.raw, &run)
	defer outcome_free(raw)
	return clone_outcome(raw, allocator)
}

// Ends the runtime's runs in progress, and every later one, with an `Aborted` error. Any thread may call it. Calls the
// run was waiting for must still be answered, to free them.
abort :: proc(r: ^Runtime) {
	runtime_abort(r.raw)
}

destroy_outcome :: proc(outcome: Outcome, allocator := context.allocator) {
	delete(outcome.value_json, allocator)
	if error, failed := outcome.error.?; failed {
		delete(error.kind, allocator)
		delete(error.message, allocator)
	}
	delete_strings(outcome.logs, allocator)
}

// Answers `call` with `value`, as `core:encoding/json` marshals it. If it can't, the call fails with that error.
//
// `seq` is for durable runs: the call's place in the order results reach the program, counted from 0 without gaps.
reply :: proc(call: Call, value: any, seq: Maybe(u64) = nil) {
	runtime.DEFAULT_TEMP_ALLOCATOR_TEMP_GUARD()
	data, err := json.marshal(value, allocator = context.temp_allocator)
	if err != nil {
		reply_error(call, fmt.tprintf("the result of %s can't be written as JSON: %v", call.name, err), seq)
		return
	}
	reply_json(call, string(data), seq)
}

// Answers `call` with a result that is JSON already.
reply_json :: proc(call: Call, value_json: string, seq: Maybe(u64) = nil) {
	answer(call, true, value_json, seq)
}

// Answers `call` with a failure, which the program sees as a thrown `Error` with `reason` as its message.
reply_error :: proc(call: Call, reason: string, seq: Maybe(u64) = nil) {
	answer(call, false, reason, seq)
}

@(private)
answer :: proc(call: Call, ok: bool, text: string, seq: Maybe(u64)) {
	seq, text := seq, text
	place: ^u64
	if value, given := &seq.?; given {
		place = value
	}
	call_reply(call.handle, place, ok, &text)
}

// The `context` of the innermost execute call on this thread, for its callbacks: the library calls the host on the
// thread that runs the program, and only while it does.
@(private, thread_local)
running: ^Running

@(private)
Running :: struct {
	ctx:   runtime.Context,
	outer: ^Running,
}

@(private)
on_call :: proc "c" (data: rawptr, raw: ^Raw_Call) {
	context = running.ctx
	r := (^Runtime)(data)
	r.host.call(r.host.data, Call{raw.key, raw.name, raw.args_json, raw})
}

@(private)
clone_outcome :: proc(raw: ^Raw_Outcome, allocator: runtime.Allocator) -> (outcome: Outcome) {
	outcome.logs = clone_strings(raw.logs, allocator)
	if raw.ok {
		outcome.value_json = strings.clone(raw.value_json, allocator)
	} else {
		outcome.error = Program_Error {
			kind    = strings.clone(raw.error_kind, allocator),
			message = strings.clone(raw.error_message, allocator),
		}
	}
	return
}

@(private)
clone_strings :: proc(list: []string, allocator: runtime.Allocator) -> []string {
	cloned := make([]string, len(list), allocator)
	for text, i in list {
		cloned[i] = strings.clone(text, allocator)
	}
	return cloned
}

@(private)
delete_strings :: proc(list: []string, allocator: runtime.Allocator) {
	for text in list {
		delete(text, allocator)
	}
	delete(list, allocator)
}
