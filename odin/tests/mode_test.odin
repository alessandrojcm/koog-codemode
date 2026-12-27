package tests

import "core:encoding/json"
import "core:fmt"
import "core:strings"
import "core:sync"
import "core:testing"
import "core:time"

import "../codemode"

Pair :: struct {
	a: f64 `about:"First operand."`,
	b: f64 `about:"Second operand."`,
}

plus :: proc(args: Pair, _: codemode.Program_Call) -> (f64, codemode.Tool_Error) {
	return args.a + args.b, nil
}

divide :: proc(args: Pair, _: codemode.Program_Call) -> (f64, codemode.Tool_Error) {
	if args.b == 0 {
		return 0, "Division by zero"
	}
	return args.a / args.b, nil
}

Nothing :: struct {}

arithmetic :: proc() -> []codemode.Tool {
	tools := make([]codemode.Tool, 2, context.temp_allocator)
	tools[0] = codemode.tool("divide", "Divides a by b.", divide)
	tools[1] = codemode.tool("plus", "Adds two numbers.", plus)
	return tools
}

// What the LLM reads of `code`'s result.
rendered :: proc(t: ^testing.T, mode: codemode.Code_Mode, code: string, loc := #caller_location) -> string {
	result, err := codemode.run(mode, code)
	defer codemode.destroy_result(result)
	testing.expect_value(t, err, nil, loc)
	return codemode.render(result, context.temp_allocator)
}

expect_has :: proc(t: ^testing.T, text, part: string, loc := #caller_location) {
	testing.expectf(t, strings.contains(text, part), "%q should have %q", text, part, loc = loc)
}

@(test)
a_program_chains_typed_tools :: proc(t: ^testing.T) {
	mode := codemode.Code_Mode{tools = arithmetic()}
	code := `const [a, b] = await Promise.all([tools.plus({ a: 1, b: 2 }), tools.plus({ a: 3, b: 4 })]);
		console.log('sum', a); return { z: a * b, a: [] }`
	testing.expect_value(t, rendered(t, mode, code), "{\"z\":21,\"a\":[]}\n\nconsole output:\nsum 3")
	testing.expect_value(t, rendered(t, mode, "let x"), "null")
}

@(test)
tools_of_one_promise_all_run_at_the_same_time :: proc(t: ^testing.T) {
	Args :: struct {
		i: int,
	}
	meet :: proc(everyone: ^sync.Barrier, args: Args, call: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		// Only once all 50 are here does any return.
		sync.barrier_wait(everyone)
		return args.i, nil
	}
	everyone: sync.Barrier
	sync.barrier_init(&everyone, 50)
	mode := codemode.Code_Mode{tools = {codemode.tool("meet", "", &everyone, meet)}}
	code := "return (await Promise.all([...Array(50).keys()].map(i => tools.meet({ i })))).join()"
	b := strings.builder_make(context.temp_allocator)
	for i in 0 ..< 50 {
		fmt.sbprintf(&b, "%s%d", "," if i > 0 else "", i)
	}
	testing.expect_value(t, rendered(t, mode, code), fmt.tprintf("%q", strings.to_string(b)))
}

@(test)
a_tool_learns_where_its_call_came_from :: proc(t: ^testing.T) {
	Who :: struct {
		index:         int,
		key, run, by, id: string,
	}
	who :: proc(_: Nothing, call: codemode.Program_Call) -> (Who, codemode.Tool_Error) {
		return {call.index, call.key, call.run_id, call.code_mode_tool, call.code_mode_call_id}, nil
	}
	mode := codemode.Code_Mode{tools = {codemode.tool("who", "", who)}}
	options := codemode.Run_Options {
		session_id = "a:b",
		call_id    = "c1",
	}
	result, err := codemode.run(mode, "await tools.who(); return tools.who({})", options, context.temp_allocator)
	testing.expect_value(t, err, nil)
	got: Who
	_, ok := codemode.decode_value(result, &got, context.temp_allocator)
	testing.expect(t, ok)
	testing.expect_value(t, got.index, 1)
	testing.expect_value(t, got.run, `a\:b:c1`)
	testing.expect_value(t, got.by, "run_code")
	testing.expect_value(t, got.id, "c1")
	testing.expect(t, strings.has_prefix(got.key, `a\:b:c1:`) && strings.has_suffix(got.key, ":1"), got.key)
	testing.expect_value(t, len(got.key), len(`a\:b:c1:`) + 16 + len(":1"))
}

@(test)
a_program_doesnt_wait_for_a_tool_it_never_awaited_and_run_does :: proc(t: ^testing.T) {
	stuck :: proc(ended: ^bool, _: Nothing, call: codemode.Program_Call) -> (bool, codemode.Tool_Error) {
		for !codemode.cancelled(call) {
			time.sleep(time.Millisecond)
		}
		sync.atomic_store(ended, true)
		return true, nil
	}
	ended: bool
	mode := codemode.Code_Mode{tools = {codemode.tool("stuck", "", &ended, stuck)}}
	testing.expect_value(t, rendered(t, mode, "tools.stuck({}); return 1"), "1")
	testing.expect(t, sync.atomic_load(&ended), "run returns once its tools have")
}

@(test)
text_may_hold_anything :: proc(t: ^testing.T) {
	Args :: struct {
		s: string,
	}
	echo :: proc(args: Args, _: codemode.Program_Call) -> (string, codemode.Tool_Error) {
		return args.s, nil
	}
	garbled :: proc(_: Nothing, _: codemode.Program_Call) -> (string, codemode.Tool_Error) {
		return "", "bad \xff"
	}
	mode := codemode.Code_Mode{tools = {codemode.tool("echo", "", echo), codemode.tool("garbled", "", garbled)}}
	testing.expect_value(t, rendered(t, mode, `const s = '\u0000 ☃ 😀'; return await tools.echo({ s }) === s`), "true")
	code := "try { await tools.garbled({}) } catch (e) { return e.message }"
	testing.expect_value(t, rendered(t, mode, code), "\"bad \uFFFD\"")
	testing.expect_value(t, rendered(t, mode, "return '\xff'"), "\"\uFFFD\"")
}

@(test)
a_failed_program_lists_the_calls_that_completed :: proc(t: ^testing.T) {
	mode := codemode.Code_Mode{tools = arithmetic()}
	text := rendered(
		t,
		mode,
		`await tools.plus({ b: 2, a: 1 }); try { await tools.divide({ a: 1, b: 0 }) } catch (e) {}
		console.log('nearly done'); throw new Error('boom')`,
	)
	testing.expect(t, strings.has_prefix(text, "ExecutionFailure: Error: boom"), text)
	expect_has(
		t,
		text,
		"\n\n2 tool calls completed before the failure, and their effects took place; reuse their results instead of " +
		"calling again:\ntools.plus({\"b\":2,\"a\":1}) returned 3.0\ntools.divide({\"a\":1,\"b\":0}) threw: Division by zero" +
		"\n\nconsole output:\nnearly done",
	)
}

@(test)
only_the_latest_calls_that_fit_are_shown :: proc(t: ^testing.T) {
	calls := make([]codemode.Completed_Call, 200, context.temp_allocator)
	for &call, i in calls {
		value := fmt.tprintf("%q", strings.repeat("x", i * 10, context.temp_allocator))
		call = {"fetch", fmt.tprintf(`{{"page":%d}}`, i), {value, false}}
	}
	failed := codemode.Program_Failure {
		kind    = "ExecutionFailure",
		message = "Error: boom",
		calls   = calls,
	}
	text := codemode.render(failed, context.temp_allocator)
	lines := strings.split_lines(text, context.temp_allocator)
	expect_has(t, lines[2], "200 tool calls completed")
	expect_has(t, lines[2], fmt.tprintf("(%d earlier not shown):", 200 - (len(lines) - 3)))
	last := lines[len(lines) - 1]
	testing.expect(t, strings.has_prefix(last, `tools.fetch({"page":199}) returned "xxx`), last)
	testing.expect_value(t, strings.rune_count(last), 300)
	testing.expect(t, strings.rune_count(text) < 4_300, "the calls should be cut")
}

@(test)
a_program_that_cannot_run_says_why :: proc(t: ^testing.T) {
	mode := codemode.Code_Mode{tools = arithmetic()}
	expect_has(t, rendered(t, mode, "return ("), "ParseError: ")
	expect_has(
		t,
		rendered(t, mode, "return tools.times({ a: 1 })"),
		"ExecutionFailure: TypeError: tools.times is not a function. The tools are divide, plus.",
	)
	expect_has(t, rendered(t, {}, "return tools.times()"), "is not a function. There are no tools.")
	expect_has(t, rendered(t, mode, "return tools.plus(1, 2)"), "TypeError: tools.plus takes one object of named arguments")
}

@(test)
every_result_survives_its_journals_json :: proc(t: ^testing.T) {
	mode := codemode.Code_Mode {
		tools = arithmetic(),
		limits = codemode.Limits{timeout = 100 * time.Millisecond},
	}
	for code in ([]string {
			"return { b: 1.5, a: [null] }",
			"console.log('x'); return 'é'",
			"await tools.plus({a:1,b:1}); try { await tools.divide({a:1,b:0}) } catch {}; throw 1",
			"while (true) {}",
		}) {
		result, err := codemode.run(mode, code, allocator = context.temp_allocator)
		testing.expect_value(t, err, nil)
		text := codemode.result_to_json(result, context.temp_allocator)
		again, ok := codemode.result_from_json(text, context.temp_allocator)
		testing.expect(t, ok, text)
		testing.expect_value(t, codemode.result_to_json(again, context.temp_allocator), text)
		testing.expect_value(
			t,
			codemode.render(again, context.temp_allocator),
			codemode.render(result, context.temp_allocator),
		)
	}

	// What the other libraries write.
	theirs := `{"type":"failure","kind":"K","message":"m","calls":[{"tool":"t","args":{},"result":3.0}]}`
	result, ok := codemode.result_from_json(theirs, context.temp_allocator)
	testing.expect(t, ok)
	testing.expect_value(t, codemode.result_to_json(result, context.temp_allocator), theirs)
	for text in ([]string{"1", "{}", `{"type":"other"}`, "{"}) {
		_, ok = codemode.result_from_json(text, context.temp_allocator)
		testing.expect(t, !ok, text)
	}
}

@(test)
a_value_is_decoded_by_its_type :: proc(t: ^testing.T) {
	N :: struct {
		n: int,
	}
	value: N
	decode :: proc(t: ^testing.T, value: ^N, code: string) -> (string, bool) {
		result, _ := codemode.run({}, code, allocator = context.temp_allocator)
		return codemode.decode_value(result, value, context.temp_allocator)
	}
	_, ok := decode(t, &value, "return { n: 3, more: 1 }")
	testing.expect(t, ok)
	testing.expect_value(t, value.n, 3)
	problems: string
	problems, ok = decode(t, &value, "return {}")
	testing.expect(t, !ok)
	testing.expect_value(t, problems, `"value.n" is missing (number)`)
	_, ok = decode(t, &value, "throw 1")
	testing.expect(t, !ok)
}

@(test)
arguments_that_dont_match_are_named_and_the_tool_doesnt_run :: proc(t: ^testing.T) {
	Item :: struct {
		name:  string,
		price: f64,
	}
	Mood :: enum {
		HAPPY,
		SAD,
	}
	Total :: struct {
		items:    []Item,
		discount: int,
		note:     Maybe(string),
		mood:     Maybe(Mood),
		tiny:     Maybe(u8),
	}
	Seen :: struct {
		first: string,
		mood:  Mood,
		tiny:  int,
	}
	total :: proc(args: Total, _: codemode.Program_Call) -> (Seen, codemode.Tool_Error) {
		return {args.items[0].name, args.mood.? or_else .HAPPY, int(args.tiny.? or_else 0)}, nil
	}
	tools := []codemode.Tool{codemode.tool("total", "", total), codemode.tool("plus", "", plus)}
	mode := codemode.Code_Mode {
		tools = tools,
	}
	message :: proc(t: ^testing.T, mode: codemode.Code_Mode, call: string) -> string {
		code := fmt.tprintf("try {{ return await %s }} catch (e) {{ console.log(e.message) }}", call)
		return strings.trim_prefix(rendered(t, mode, code), "null\n\nconsole output:\n")
	}
	PREFIX :: "tools.plus({ a: number, b: number }) was called with arguments that don't match its signature: "
	testing.expect_value(
		t,
		message(t, mode, "tools.plus({ a: 1, b: 'two' })"),
		PREFIX + `"b" must be number, got "two" (string).`,
	)
	testing.expect_value(
		t,
		message(t, mode, "tools.plus({ a: 1, c: 2 })"),
		PREFIX + `"b" is missing (number); "c" is not an argument.`,
	)
	nested := message(t, mode, "tools.total({ items: [{ name: 'a', price: 1 }, { name: 'b', x: 1 }], discount: 0.5 })")
	expect_has(
		t,
		nested,
		`tools.total({ items: Array<{ name: string, price: number }>, discount: number, note?: string, mood?: "HAPPY" | "SAD", tiny?: number })`,
	)
	expect_has(
		t,
		nested,
		`"items[1].price" is missing (number); "items[1].x" is not a field of { name: string, price: number }; "discount" must be an integer, got 0.5 (number).`,
	)
	long := message(t, mode, "tools.plus({ a: 1, b: 'x'.repeat(100) })")
	expect_has(t, long, "xxx… (string)")

	GOOD :: "tools.total({ items: [{ name: 'a', price: 1.5 }], discount: 2.0, note: null, "
	testing.expect_value(t, message(t, mode, GOOD + "mood: 'SAD', tiny: 255 })"), `{"first":"a","mood":"SAD","tiny":255}`)
	expect_has(t, message(t, mode, GOOD + "mood: 'ANGRY' })"), `"mood" must be "HAPPY" | "SAD", got "ANGRY" (string).`)
	expect_has(t, message(t, mode, GOOD + "tiny: 256 })"), `"tiny" must be from 0 to 255, got 256`)
	expect_has(t, message(t, mode, GOOD + "tiny: -1 })"), `"tiny" must be from 0 to 255, got -1`)
}

@(test)
the_description_gives_each_tool_as_a_signature :: proc(t: ^testing.T) {
	D :: struct {
		d: int,
	}
	C :: struct {
		c: D,
	}
	B :: struct {
		b: C,
	}
	Result :: struct {
		deep:   struct {
			a: B,
		},
		tags:   []string,
		counts: map[string]int,
		any:    json.Value,
		named:  string `json:"called" about:"unused"`,
		hidden: int `json:"-"`,
		note:   Maybe(string),
	}
	t_ :: proc(_: Nothing, _: codemode.Program_Call) -> (r: Result, e: codemode.Tool_Error) {
		return
	}
	words := codemode.input("words", "The words.", proc(text: string) -> []string {
		return strings.fields(text, context.temp_allocator)
	})
	mode := codemode.Code_Mode {
		name   = "calc",
		tools  = {codemode.tool("plus", "Adds two numbers.", plus), codemode.tool("t", "", t_)},
		inputs = {words},
	}
	definition := codemode.definition(mode, context.temp_allocator)
	testing.expect_value(t, definition.name, "calc")
	testing.expect_value(
		t,
		definition.parameters_json,
		`{"type":"object","properties":{"code":{"type":"string","description":"The JavaScript program to run."}},"required":["code"],"additionalProperties":false}`,
	)
	testing.expect(t, strings.has_prefix(definition.description, "Runs a JavaScript program"))
	expect_has(
		t,
		definition.description,
		"\n- tools.plus({ a: number, b: number }): Promise<number> // Adds two numbers.\n    a: First operand.\n    b: Second operand.\n",
	)
	expect_has(
		t,
		definition.description,
		"- tools.t(): Promise<{ deep: { a: { b: object } }, tags: Array<string>, counts: Record<string, number>, any: unknown, called: string, note?: string }>\n",
	)
	expect_has(t, definition.description, "\n- inputs.words: Array<string> // The words.\n")

	result, err := codemode.run(mode, "return inputs.words.length", {input = string("a b c")}, context.temp_allocator)
	testing.expect_value(t, err, nil)
	testing.expect_value(t, codemode.render(result, context.temp_allocator), "3")
	_, err = codemode.run(mode, "return 1", {input = 1})
	kind, _ := codemode.kind_of(err)
	testing.expect_value(t, kind, codemode.Failure_Kind.Setup)
}

@(test)
a_tools_schema :: proc(t: ^testing.T) {
	Kind :: enum {
		x,
		y,
	}
	Args :: struct {
		a: Kind `about:"A."`,
		b: Maybe([]int),
		c: union {
			string,
			f64,
		},
	}
	f :: proc(_: Args, _: codemode.Program_Call) -> (r: int, e: codemode.Tool_Error) {
		return
	}
	definition := codemode.tool_definition(codemode.tool("f", "F.", f), context.temp_allocator)
	testing.expect_value(
		t,
		definition.parameters_json,
		`{"type":"object","properties":{"a":{"type":"string","enum":["x","y"],"description":"A."},"b":{"type":"array","items":{"type":"integer"}},"c":{"anyOf":[{"type":"string"},{"type":"number"}]}},"required":["a","c"],"additionalProperties":false}`,
	)
}

Naps :: struct {
	mutex:             sync.Mutex,
	now, most, naps: int,
}

nap :: proc(
	naps: ^Naps,
	args: struct {
		ms: int,
	},
	call: codemode.Program_Call,
) -> (
	int,
	codemode.Tool_Error,
) {
	sync.mutex_lock(&naps.mutex)
	naps.now += 1
	naps.naps += 1
	naps.most = max(naps.most, naps.now)
	sync.mutex_unlock(&naps.mutex)
	time.sleep(time.Duration(args.ms) * time.Millisecond)
	sync.mutex_lock(&naps.mutex)
	naps.now -= 1
	sync.mutex_unlock(&naps.mutex)
	return args.ms, nil
}

@(test)
limits_are_named_with_their_values :: proc(t: ^testing.T) {
	naps: Naps
	limited :: proc(t: ^testing.T, naps: ^Naps, limits: codemode.Limits, code: string) -> string {
		return rendered(t, {tools = {codemode.tool("nap", "", naps, nap)}, limits = limits}, code)
	}
	NAPS :: "let t = 0; for (let i = 0; i < 4; i++) t += await tools.nap({ ms: 100 }); return t"
	SPIN :: "while (true) {}"

	expect_has(
		t,
		limited(t, &naps, {timeout = 250 * time.Millisecond}, NAPS),
		"TimeoutExceeded: Execution timed out after 250ms.\nLimit: timeout = 250ms, wall-clock time with tool waits included.",
	)
	cpu := codemode.Limits {
		timeout = 250 * time.Millisecond,
		clock      = .Thread_CPU,
	}
	testing.expect_value(t, limited(t, &naps, cpu, NAPS), "400")
	expect_has(
		t,
		limited(t, &naps, cpu, SPIN),
		"Limit: timeout = 250ms, CPU time, with tool waits allowed up to ten times the limit.",
	)
	testing.expect_value(
		t,
		limited(t, &naps, {slice = 150 * time.Millisecond}, SPIN),
		"SliceExceeded: The program ran longer than 150ms without awaiting.\nLimit: slice = 150ms of computing between two " +
		"tool results, wall-clock time with tool waits included.",
	)
	testing.expect_value(
		t,
		limited(t, &naps, {max_steps = 10_000}, "let t = 0; for (let i = 0; i < 1000000; i++) t += i; return t"),
		"StepExceeded: The program ran more than 10000 steps.\nLimit: max_steps = 10000.",
	)
	heap := limited(t, &naps, {max_heap_bytes = 1 << 20}, "const a = []; while (true) a.push({ i: a.length })")
	expect_has(t, heap, "\nLimit: max_heap_bytes = 1048576.")

	naps = {}
	calls := limited(t, &naps, {max_tool_calls = 2}, "for (let i = 0; i < 3; i++) await tools.nap({ ms: 1 })")
	expect_has(t, calls, "ToolCallLimitExceeded: Error: The program made more than 2 tool calls; tools.nap was not called.")
	expect_has(t, calls, "\nLimit: max_tool_calls = 2 per program.\n\n2 tool calls completed")
	testing.expect_value(t, naps.naps, 2)

	naps = {}
	all := limited(
		t,
		&naps,
		{max_concurrent_tool_calls = 3},
		"return (await Promise.all(Array.from({ length: 12 }, () => tools.nap({ ms: 20 })))).length",
	)
	testing.expect_value(t, all, "12")
	testing.expect_value(t, naps.most, 3)
	testing.expect_value(t, naps.naps, 12)
}
