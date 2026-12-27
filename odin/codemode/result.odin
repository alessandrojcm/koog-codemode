package codemode

import "core:encoding/json"
import "core:fmt"
import "core:strings"

// How a program ended. `render` is what the LLM reads.
Result :: union #no_nil {
	Success,
	Program_Failure,
}

Success :: struct {
	// The program's value, as it wrote it.
	value_json: string,
	logs:       []string,
}

Program_Failure :: struct {
	// `ParseError`, `ExecutionFailure` for an uncaught exception, `TimeoutExceeded` and the other limits' kinds (see
	// `Limits`), or `ABANDONED` (see `abandon`). A newer runtime can add kinds.
	kind:    string,
	message: string,
	// The limit the program went over, if it did.
	limit:   string,
	logs:    []string,
	// The tool calls that completed, in the order they did, so that a rewritten program needn't make them again.
	calls:   []Completed_Call,
}

// A tool call that completed before its program failed: its effects took place.
Completed_Call :: struct {
	tool:      string,
	args_json: string,
	answer:    Answer,
}

// What a program got for a call: the result's JSON, or the message of the `Error` it saw thrown.
Answer :: struct {
	text:   string,
	failed: bool,
}

@(private)
ABANDONED :: "Abandoned"

@(private)
MAX_CALL_RUNES :: 300
@(private)
MAX_CALLS_RUNES :: 4_000

// What the LLM reads: the value as JSON, or the error, the limit if it was one, and the calls that completed, the
// latest that fit; then what the program logged.
render :: proc(result: Result, allocator := context.allocator) -> string {
	b := strings.builder_make(allocator)
	logs: []string
	switch r in result {
	case Success:
		strings.write_string(&b, r.value_json)
		logs = r.logs
	case Program_Failure:
		fmt.sbprintf(&b, "%s: %s", r.kind, r.message)
		if r.limit != "" {
			fmt.sbprintf(&b, "\nLimit: %s.", r.limit)
		}
		render_calls(&b, r.calls)
		logs = r.logs
	}
	for line, i in logs {
		strings.write_string(&b, "\n\nconsole output:\n" if i == 0 else "\n")
		strings.write_string(&b, line)
	}
	return strings.to_string(b)
}

@(private)
render_calls :: proc(b: ^strings.Builder, calls: []Completed_Call) {
	if len(calls) == 0 {
		return
	}
	lines := make([]string, len(calls), context.temp_allocator)
	// The latest that fit: the program had got furthest there.
	first, used := len(calls), 0
	#reverse for call, i in calls {
		verb := "threw:" if call.answer.failed else "returned"
		line := fmt.tprintf("tools.%s(%s) %s %s", call.tool, call.args_json, verb, call.answer.text)
		if strings.rune_count(line) > MAX_CALL_RUNES {
			line = fmt.tprintf("%s…", strings.cut(line, 0, MAX_CALL_RUNES - 1))
		}
		length := strings.rune_count(line)
		if used + length > MAX_CALLS_RUNES {
			break
		}
		used += length + 1
		lines[i] = line
		first = i
	}
	fmt.sbprintf(
		b,
		"\n\n%d tool call%s completed before the failure, and their effects took place; " +
		"reuse their results instead of calling again",
		len(calls),
		"s" if len(calls) > 1 else "",
	)
	if first > 0 {
		fmt.sbprintf(b, " (%d earlier not shown)", first)
	}
	strings.write_string(b, ":")
	for line in lines[first:] {
		strings.write_string(b, "\n")
		strings.write_string(b, line)
	}
}

// Reads the program's value into `value`, fields it doesn't have being fine. False if the program failed, or its value
// has another type; `problems` says how, in the temporary allocator.
decode_value :: proc(result: Result, value: ^$T, allocator := context.allocator) -> (problems: string, ok: bool) {
	success := result.(Success) or_else Success{}
	if success.value_json == "" {
		return "the program failed", false
	}
	problems = value_problems(success.value_json, T)
	if problems != "" {
		return problems, false
	}
	if err := json.unmarshal_string(success.value_json, value, allocator = allocator); err != nil {
		return fmt.tprint(err), false
	}
	return "", true
}

// How the JSON doesn't have type `type`; "" if it does.
@(private)
value_problems :: proc(value_json: string, type: typeid) -> string {
	value, err := json.parse_string(value_json, allocator = context.temp_allocator)
	if err != nil {
		return fmt.tprint(err)
	}
	found := make([dynamic]string, context.temp_allocator)
	mismatches(&found, type, value, "value", .Ignore)
	return strings.join(found[:], "; ", context.temp_allocator)
}

// The result as JSON, as a journal keeps it: the same format in every language's implementation.
result_to_json :: proc(result: Result, allocator := context.allocator) -> string {
	b := strings.builder_make(allocator)
	switch r in result {
	case Success:
		fmt.sbprintf(&b, `{{"type":"success","value":%s`, r.value_json)
		write_strings(&b, "logs", r.logs)
	case Program_Failure:
		strings.write_string(&b, `{"type":"failure","kind":`)
		write_json_string(&b, r.kind)
		strings.write_string(&b, `,"message":`)
		write_json_string(&b, r.message)
		if r.limit != "" {
			strings.write_string(&b, `,"limit":`)
			write_json_string(&b, r.limit)
		}
		write_strings(&b, "logs", r.logs)
		for call, i in r.calls {
			strings.write_string(&b, `,"calls":[` if i == 0 else ",")
			strings.write_string(&b, `{"tool":`)
			write_json_string(&b, call.tool)
			fmt.sbprintf(&b, `,"args":%s`, json_or_string(call.args_json))
			if call.answer.failed {
				strings.write_string(&b, `,"error":`)
				write_json_string(&b, call.answer.text)
			} else {
				fmt.sbprintf(&b, `,"result":%s`, json_or_string(call.answer.text))
			}
			strings.write_string(&b, "}")
		}
		if len(r.calls) > 0 {
			strings.write_string(&b, "]")
		}
	}
	strings.write_string(&b, "}")
	return strings.to_string(b)
}

@(private)
write_strings :: proc(b: ^strings.Builder, name: string, texts: []string) {
	for text, i in texts {
		if i == 0 {
			fmt.sbprintf(b, `,"%s":[`, name)
		} else {
			strings.write_string(b, ",")
		}
		write_json_string(b, text)
	}
	if len(texts) > 0 {
		strings.write_string(b, "]")
	}
}

// The result `result_to_json` gave `text` for. False if it is no result.
result_from_json :: proc(text: string, allocator := context.allocator) -> (result: Result, ok: bool) {
	if !is_json(text) {
		return
	}
	fields := object_entries(text)
	logs := read_strings(entry(fields, "logs"), allocator)
	switch unquote(entry(fields, "type")) {
	case "success":
		return Success{strings.clone(entry(fields, "value"), allocator), logs}, true
	case "failure":
		items := array_items(entry(fields, "calls"))
		calls := make([]Completed_Call, len(items), allocator)
		for item, i in items {
			call := object_entries(item)
			error := entry(call, "error")
			calls[i] = {
				tool      = strings.clone(unquote(entry(call, "tool")), allocator),
				args_json = strings.clone(entry(call, "args"), allocator),
				answer    = {strings.clone(unquote(error) if error != "" else entry(call, "result"), allocator), error != ""},
			}
		}
		return Program_Failure {
				kind = strings.clone(unquote(entry(fields, "kind")), allocator),
				message = strings.clone(unquote(entry(fields, "message")), allocator),
				limit = strings.clone(unquote(entry(fields, "limit")), allocator),
				logs = logs,
				calls = calls,
			},
			true
	}
	delete_strings(logs, allocator)
	return
}

@(private)
read_strings :: proc(text: string, allocator := context.allocator) -> []string {
	items := array_items(text)
	texts := make([]string, len(items), allocator)
	for item, i in items {
		texts[i] = strings.clone(unquote(item), allocator)
	}
	return texts
}

// Frees a result that `run` or `result_from_json` made.
destroy_result :: proc(result: Result, allocator := context.allocator) {
	switch r in result {
	case Success:
		delete(r.value_json, allocator)
		delete_strings(r.logs, allocator)
	case Program_Failure:
		delete(r.kind, allocator)
		delete(r.message, allocator)
		delete(r.limit, allocator)
		delete_strings(r.logs, allocator)
		for call in r.calls {
			delete(call.tool, allocator)
			delete(call.args_json, allocator)
			delete(call.answer.text, allocator)
		}
		delete(r.calls, allocator)
	}
}
