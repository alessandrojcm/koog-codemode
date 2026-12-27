package codemode

import "base:intrinsics"
import "core:crypto"
import "core:encoding/hex"
import "core:encoding/json"
import "core:fmt"
import "core:strings"
import "core:sync"

// One code-mode tool: what an LLM needs to write programs that call `tools`, and what `run` runs them with.
//
//	mode := codemode.Code_Mode{tools = {codemode.tool("plus", "Adds two numbers.", plus)}}
//	definition := codemode.definition(mode)                      // what to give the LLM
//	result, err := codemode.run(mode, `return tools.plus({ a: 1, b: 2 })`)
//	text := codemode.render(result)                              // "3", what to send back
//
// It owns nothing. An agent may have several, each with its own name and tools, so that some programs may only read.
Code_Mode :: struct {
	// What the LLM calls the tool; `run_code` if empty.
	name:     string,
	tools:    []Tool,
	// What programs read as `inputs.<name>`.
	inputs:   []Input,
	// Nil is `DEFAULT_LIMITS`.
	limits:   Maybe(Limits),
	// Told of programs, tool calls and durable runs, for logs, metrics and traces.
	observer: Observer,
}

// A tool as an LLM API wants it.
Definition :: struct {
	name, description: string,
	// JSON Schema.
	parameters_json:   string,
}

// A value programs read as `inputs.<name>`, so that data the caller already holds reaches a program without the LLM
// copying it into the program's source, which costs output tokens and risks a misquote. Make one with `input`.
Input :: struct {
	name, description: string,
	type:              typeid,
	value_json:        proc(source: any) -> (value_json: string, err: Error),
}

// Makes an input that `value` computes at each run from `Run_Options.input`, which must be an `S`:
//
//	codemode.input("invoices", "The invoices to charge.", proc(invoices: []int) -> []int {return invoices})
//
// It must give the same on every attempt of a durable run, whose program hash covers it. What it allocates belongs in
// the temporary allocator.
input :: proc(name, description: string, $value: proc(source: $S) -> $T) -> Input {
	return {
		name = name,
		description = description,
		type = T,
		value_json = proc(source: any) -> (value_json: string, err: Error) {
			if source.data == nil || source.id != typeid_of(S) {
				return "", failure(.Setup, "a program input is made from a %v, but the run was given a %v", typeid_of(S), source.id)
			}
			data, e := json.marshal(value((^S)(source.data)^), JSON_OPTIONS, context.temp_allocator)
			if e != nil {
				return "", failure(.Setup, "a program input can't be written as JSON: %v", e)
			}
			return string(data), nil
		},
	}
}

@(private)
JSON_OPTIONS :: json.Marshal_Options {
	use_enum_names   = true,
	sort_maps_by_key = true,
}

// Asks for work to end: set `set` with `stop`. Work inside other work looks at the outer one's too.
Stop :: struct {
	set:   bool,
	outer: ^Stop,
}

stop :: proc(s: ^Stop) {
	intrinsics.atomic_store(&s.set, true)
}

stopping :: proc(s: ^Stop) -> bool {
	for at := s; at != nil; at = at.outer {
		if intrinsics.atomic_load(&at.set) {
			return true
		}
	}
	return false
}

@(private)
mode_name :: proc(mode: Code_Mode) -> string {
	return mode.name if mode.name != "" else "run_code"
}

// Panics on names that would hide one another: a mistake in the host's code.
@(private)
check_names :: proc(mode: Code_Mode) {
	for t, i in mode.tools {
		fmt.assertf(t.name != mode_name(mode), "a code-mode tool and one of its tools are both named %q", t.name)
		for other in mode.tools[:i] {
			fmt.assertf(t.name != other.name, "a code-mode tool has two tools named %q", t.name)
		}
	}
	for value, i in mode.inputs {
		fmt.assertf(is_identifier(value.name), "a program input's name must be a JavaScript identifier, was %q", value.name)
		for other in mode.inputs[:i] {
			fmt.assertf(value.name != other.name, "a code-mode tool has two inputs named %q", value.name)
		}
	}
}

@(private)
is_identifier :: proc(text: string) -> bool {
	for i in 0 ..< len(text) {
		switch text[i] {
		case 'a' ..= 'z', 'A' ..= 'Z', '_', '$':
		case '0' ..= '9':
			if i == 0 {
				return false
			}
		case:
			return false
		}
	}
	return text != ""
}

// The code-mode tool as an LLM API wants it. Free it with `destroy_definition`.
definition :: proc(mode: Code_Mode, allocator := context.allocator) -> Definition {
	check_names(mode)
	Code :: struct {
		code: string `about:"The JavaScript program to run."`,
	}
	return make_definition(mode_name(mode), describe(mode), Code, allocator)
}

// A tool as an LLM API wants it, for an agent whose LLM calls it directly. Free it with `destroy_definition`.
tool_definition :: proc(t: Tool, allocator := context.allocator) -> Definition {
	return make_definition(t.name, t.description, t.params, allocator)
}

@(private)
make_definition :: proc(name, description: string, params: typeid, allocator := context.allocator) -> Definition {
	b := strings.builder_make(allocator)
	write_schema(&b, params)
	return {strings.clone(name, allocator), strings.clone(description, allocator), strings.to_string(b)}
}

destroy_definition :: proc(d: Definition, allocator := context.allocator) {
	delete(d.name, allocator)
	delete(d.description, allocator)
	delete(d.parameters_json, allocator)
}

// What the LLM reads about a code-mode tool: what a program is, its tools as signatures, and its inputs.
@(private)
describe :: proc(mode: Code_Mode) -> string {
	b := strings.builder_make(context.temp_allocator)
	strings.write_string(
		&b,
		"Runs a JavaScript program and returns its completion value as JSON; top-level `await` and `return` work.\n" +
		"The program has no I/O. It reaches the outside only through these async functions, each taking one object of " +
		"named arguments:\n",
	)
	for t in mode.tools {
		fmt.sbprintf(&b, "- %s: Promise<%s>", signature(t), typescript(t.result, RESULT_DEPTH))
		write_comment(&b, t.description)
		for field in required_first(fields_of(t.params)) {
			if field.about != "" {
				fmt.sbprintf(&b, "\n    %s: %s", field.name, field.about)
			}
		}
		strings.write_string(&b, "\n")
	}
	for value, i in mode.inputs {
		if i == 0 {
			strings.write_string(
				&b,
				"The program has these inputs in the read-only global `inputs`. Read them from there instead of writing their " +
				"values into the program:\n",
			)
		}
		fmt.sbprintf(&b, "- inputs.%s: %s", value.name, typescript(value.type, RESULT_DEPTH))
		write_comment(&b, value.description)
		strings.write_string(&b, "\n")
	}
	strings.write_string(
		&b,
		"Write one program for the whole task, running independent calls together with `Promise.all`. A tool's error " +
		"is thrown in the program. `console.log` output is returned too, even if the program fails; a failed " +
		"program's result also lists the tool calls that completed before it failed.",
	)
	return strings.to_string(b)
}

@(private)
write_comment :: proc(b: ^strings.Builder, text: string) {
	if text != "" {
		strings.write_string(b, " // ")
		strings.write_string(b, text)
	}
}

// The inputs' values as one canonical JSON object, or "" if there are none.
@(private)
inputs_json :: proc(mode: Code_Mode, source: any) -> (text: string, err: Error) {
	if len(mode.inputs) == 0 {
		return "", nil
	}
	b := strings.builder_make(context.temp_allocator)
	for value, i in mode.inputs {
		strings.write_string(&b, "," if i > 0 else "{")
		write_json_string(&b, value.name)
		strings.write_byte(&b, ':')
		strings.write_string(&b, value.value_json(source) or_return)
	}
	strings.write_byte(&b, '}')
	sorted := strings.builder_make(context.temp_allocator)
	canonical(&sorted, strings.to_string(b))
	return strings.to_string(sorted), nil
}

// What the limit behind error `kind` is set to, for the LLM to read after the error; "" if none.
@(private)
describe_limit :: proc(limits: Limits, kind: string) -> string {
	counts :: proc(clock: Clock) -> string {
		return(
			"CPU time, with tool waits allowed up to ten times the limit" if clock == .Thread_CPU else "wall-clock time with tool waits included" \
		)
	}
	duration :: proc(ms: u64) -> string {
		return fmt.tprintf("%ds", ms / 1000) if ms % 1000 == 0 else fmt.tprintf("%dms", ms)
	}
	switch {
	case kind == "TimeoutExceeded" && limits.timeout > 0:
		return fmt.tprintf("timeout = %s, %s", duration(milliseconds(limits.timeout)), counts(limits.clock))
	case kind == "SliceExceeded" && limits.slice > 0:
		slice := duration(milliseconds(limits.slice))
		return fmt.tprintf("slice = %s of computing between two tool results, %s", slice, counts(limits.clock))
	case kind == "StepExceeded" && limits.max_steps > 0:
		return fmt.tprintf("max_steps = %d", limits.max_steps)
	case kind == "MemoryLimitExceeded" && limits.max_heap_bytes > 0:
		return fmt.tprintf("max_heap_bytes = %d", limits.max_heap_bytes)
	case kind == "ToolCallLimitExceeded" && limits.max_tool_calls > 0:
		return fmt.tprintf("max_tool_calls = %d per program", limits.max_tool_calls)
	}
	return ""
}

// The runtime's message for a `tools.<name>` that doesn't exist, with those that do.
@(private)
list_tools :: proc(message: string, tools: []Tool) -> string {
	MISSING :: " is not a function."
	b := strings.builder_make(context.temp_allocator)
	rest := message
	for {
		at := strings.index(rest, "tools.")
		if at < 0 {
			break
		}
		end := at + len("tools.")
		for end < len(rest) && is_identifier(rest[at + len("tools."):end + 1]) {
			end += 1
		}
		name := rest[at + len("tools."):end]
		strings.write_string(&b, rest[:end])
		rest = rest[end:]
		if name == "" || !strings.has_prefix(rest, MISSING) {
			continue
		}
		strings.write_string(&b, MISSING)
		rest = rest[len(MISSING):]
		names := make([dynamic]string, context.temp_allocator)
		known := false
		for t in tools {
			append(&names, t.name)
			known |= t.name == name
		}
		if !known && len(names) == 0 {
			strings.write_string(&b, " There are no tools.")
		} else if !known {
			fmt.sbprintf(&b, " The tools are %s.", strings.join(names[:], ", ", context.temp_allocator))
		}
	}
	strings.write_string(&b, rest)
	return strings.to_string(b)
}

// `bytes` random bytes in hex, in the temporary allocator.
@(private)
random_hex :: proc(bytes: int) -> string {
	data := make([]byte, bytes, context.temp_allocator)
	crypto.rand_bytes(data)
	text, _ := hex.encode(data, context.temp_allocator)
	return string(text)
}

// ---------- Observing ----------

// Told of what happens, on the thread where it does: programs on the caller's, tools on their own. What an event holds
// is valid only during the call. The `opentelemetry` package makes spans of the events.
Observer :: struct {
	data:     rawptr,
	// The observer's own, such as the span its events are part of.
	scope:    rawptr,
	on_event: proc(observer: Observer, event: Event),
}

Event :: union {
	Program_Started,
	Program_Ended,
	Tool_Started,
	Tool_Ended,
	// Once per execution of a durable run, before its program's `Program_Ended`.
	Run_Report,
}

// A program `run` was asked to run.
Program :: struct {
	// Unique in this process.
	id:                                u64,
	// The code-mode tool's name.
	tool:                              string,
	code, session_id, call_id: string,
}

Program_Started :: struct {
	using program: Program,
}

Program_Ended :: struct {
	using program: Program,
	result:        Result,
	// What stopped the run, other than its program failing.
	err:           Error,
}

// Replayed calls don't run, so they have no events.
Tool_Started :: struct {
	tool, args_json: string,
	call:            Program_Call,
}

Tool_Ended :: struct {
	tool, args_json, result_json: string,
	err:                          Tool_Error,
	call:                         Program_Call,
}

// What one execution of a durable run did.
Run_Report :: struct {
	// Which of this process's programs it is: `Program.id`.
	program_id:               u64,
	run_id:                   string,
	// 0 if it stopped before claiming the run.
	epoch:                    i64,
	// How many results the snapshot it resumed from had delivered; 0 if it started from the start.
	resumed_from_snapshot:    u64,
	// Calls the journal answered, calls that ran and were journaled, and calls that started to run without their result
	// reaching the journal: their effects may have taken place.
	replayed, live, unjournaled: int,
	// The run had finished before, and the program didn't run.
	returned_recorded_result: bool,
	// What stopped it, other than the program's own failure.
	err:                      Error,
}

@(private)
notify :: proc(observer: Observer, event: Event) {
	if observer.on_event != nil {
		observer.on_event(observer, event)
	}
}

@(private)
next_program_id :: proc() -> u64 {
	@(static) last: u64
	return sync.atomic_add(&last, 1) + 1
}

// Runs the tool on this thread, telling `observer`.
@(private)
observed_call :: proc(
	observer: Observer,
	t: Tool,
	args_json: string,
	call: Program_Call,
) -> (
	result_json: string,
	err: Tool_Error,
) {
	notify(observer, Tool_Started{t.name, args_json, call})
	result_json, err = call_tool(t, args_json, call)
	notify(observer, Tool_Ended{t.name, args_json, result_json, err, call})
	return
}
