package codemode

import "base:intrinsics"
import "core:encoding/json"
import "core:fmt"
import "core:strings"

// A tool programs call as `tools.<name>({ ... })`. Make one of an ordinary procedure with `tool`.
Tool :: struct {
	name:        string,
	description: string,
	// A struct, whose fields are the arguments (see type.odin), and what the tool returns.
	params:      typeid,
	result:      typeid,
	// Runs the tool on arguments that were checked against `params`; the result's JSON is in the temporary allocator.
	run:         proc(data: rawptr, args_json: string, call: Program_Call) -> (result_json: string, err: Tool_Error),
	data:        rawptr,
}

// Where a tool call comes from.
Program_Call :: struct {
	// `<run id>:<generation>:<call index>`. In a durable run, a call that was in flight when the run died is made again
	// with the same key, so a tool with side effects dedupes on it: see `once`. Otherwise no key ever repeats.
	key:               string,
	run_id:            string,
	// The call's place in program order, from 0; -1 if the LLM called the tool directly.
	index:             int,
	// The code-mode call whose program made it. Empty if the LLM called the tool directly.
	code_mode_tool:    string,
	code_mode_call_id: string,
	// The execution the call is part of, as `Program.id`; 0 if the LLM called the tool directly.
	program_id:        u64,
	// Set once no one waits for the result. The run returns only when its tools have, so a slow tool should look at it:
	// see `cancelled`.
	stop:              ^Stop,
}

// How a tool fails.
Tool_Error :: union {
	// The program sees an `Error` with this message, which it may catch. It is copied when the tool returns.
	string,
	// Ends the run, without the program or the journal seeing the call end, as if its process had died. Copied too.
	Failure,
}

// Whether the program that made `call` has ended, or must.
cancelled :: proc(call: Program_Call) -> bool {
	return stopping(call.stop)
}

// Makes a tool of `run`, whose argument is a struct:
//
//	Pair :: struct { a, b: f64 }
//
//	plus :: proc(args: Pair, call: codemode.Program_Call) -> (sum: f64, err: codemode.Tool_Error) {
//		return args.a + args.b, nil
//	}
//
//	codemode.tool("plus", "Adds two numbers.", plus)
//
// Odin has no closures, so a tool that needs more than its arguments is made with a pointer, which it gets first:
//
//	charge :: proc(ledger: ^Ledger, invoice: Invoice, call: codemode.Program_Call) -> (Receipt, codemode.Tool_Error) {...}
//
//	codemode.tool("charge", "Charges a customer.", &ledger, charge)
//
// Arguments that don't match the struct never reach `run`: the program gets an `Error` that says how they differ. `run`
// runs on a thread of its own, with the `context` the program was run with but for the temporary allocator, which is
// the thread's: `args`, and a result allocated there, live long enough.
tool :: proc {
	tool_of_args,
	tool_of_state,
}

tool_of_args :: proc(
	name, description: string,
	$run: proc(args: $A, call: Program_Call) -> ($R, Tool_Error),
) -> Tool where intrinsics.type_is_struct(A) {
	return {
		name = name,
		description = description,
		params = A,
		result = R,
		run = proc(_: rawptr, args_json: string, call: Program_Call) -> (result_json: string, err: Tool_Error) {
			args: A
			read_args(args_json, &args) or_return
			return result_json_of(run(args, call) or_return)
		},
	}
}

tool_of_state :: proc(
	name, description: string,
	state: ^$S,
	$run: proc(state: ^S, args: $A, call: Program_Call) -> ($R, Tool_Error),
) -> Tool where intrinsics.type_is_struct(A) {
	return {
		name = name,
		description = description,
		params = A,
		result = R,
		data = state,
		run = proc(data: rawptr, args_json: string, call: Program_Call) -> (result_json: string, err: Tool_Error) {
			args: A
			read_args(args_json, &args) or_return
			return result_json_of(run((^S)(data), args, call) or_return)
		},
	}
}

@(private)
read_args :: proc(args_json: string, args: any) -> Tool_Error {
	if e := json.unmarshal_any(transmute([]byte)args_json, args, allocator = context.temp_allocator); e != nil {
		return fmt.tprintf("the arguments could not be read: %v", e)
	}
	return nil
}

@(private)
result_json_of :: proc(result: any) -> (result_json: string, err: Tool_Error) {
	data, e := json.marshal(result, JSON_OPTIONS, context.temp_allocator)
	if e != nil {
		return "", fmt.tprintf("the result can't be written as JSON: %v", e)
	}
	return string(data), nil
}

// `tools.<name>({ <arguments> })`, how a program calls the tool. In the temporary allocator.
signature :: proc(t: Tool) -> string {
	b := strings.builder_make(context.temp_allocator)
	fmt.sbprintf(&b, "tools.%s(", t.name)
	if fields := required_first(fields_of(t.params)); len(fields) > 0 {
		write_fields(&b, fields)
	}
	strings.write_string(&b, ")")
	return strings.to_string(b)
}

@(private)
required_first :: proc(fields: []Field) -> []Field {
	ordered := make([dynamic]Field, 0, len(fields), context.temp_allocator)
	for optional in ([]bool{false, true}) {
		for field in fields {
			if field.optional == optional {
				append(&ordered, field)
			}
		}
	}
	return ordered[:]
}

// Runs the tool, unless `args_json` doesn't match its parameters. In the temporary allocator.
@(private)
call_tool :: proc(t: Tool, args_json: string, call: Program_Call) -> (result_json: string, err: Tool_Error) {
	args, parsed := json.parse_string(args_json, allocator = context.temp_allocator)
	object, is_object := args.(json.Object)
	if parsed != nil || !is_object {
		return "", fmt.tprintf("tools.%s takes one object of named arguments", t.name)
	}
	found := make([dynamic]string, context.temp_allocator)
	field_mismatches(&found, t.params, object, "", .Refuse)
	for name in unknown_fields(t.params, object) {
		append(&found, fmt.tprintf(`"%s" is not an argument`, name))
	}
	if len(found) > 0 {
		problems := strings.join(found[:], "; ", context.temp_allocator)
		return "", fmt.tprintf(
			"%s was called with arguments that don't match its signature: %s.",
			signature(t),
			problems,
		)
	}
	return t.run(t.data, args_json, call)
}
