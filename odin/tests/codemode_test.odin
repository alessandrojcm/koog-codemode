package tests

import "core:encoding/json"
import "core:fmt"
import "core:strings"
import "core:sync"
import "core:testing"
import "core:thread"
import "core:time"

import "../codemode"

TOOLS := []string{"add", "echo", "fail"}

// `add({ a, b })`, `echo({ v })` and `fail({ reason })`, each answered before the callback returns.
simple :: proc(_: rawptr, call: codemode.Call) {
	switch call.name {
	case "add":
		args: struct {
			a, b: f64,
		}
		if json.unmarshal_string(call.args_json, &args, allocator = context.temp_allocator) != nil {
			codemode.reply_error(call, "add takes two numbers")
			return
		}
		codemode.reply(call, args.a + args.b)
	case "echo":
		codemode.reply_json(call, field(call.args_json, "v"))
	case "fail":
		reason := field(call.args_json, "reason")
		codemode.reply_error(call, strings.trim(reason, `"`))
	}
}

// The JSON of field `name` of the JSON object `object`.
field :: proc(object, name: string) -> string {
	value, _ := json.parse_string(object, allocator = context.temp_allocator)
	data, _ := json.marshal(value.(json.Object)[name], allocator = context.temp_allocator)
	return string(data)
}

expect_value :: proc(t: ^testing.T, outcome: codemode.Outcome, value: string, loc := #caller_location) {
	testing.expect_value(t, outcome.error, nil, loc)
	testing.expect_value(t, outcome.value_json, value, loc)
}

expect_error :: proc(t: ^testing.T, outcome: codemode.Outcome, kind: string, loc := #caller_location) -> string {
	error, failed := outcome.error.?
	testing.expect(t, failed, "the program should have failed", loc = loc)
	testing.expect_value(t, error.kind, kind, loc)
	testing.expect_value(t, outcome.value_json, "", loc)
	return error.message
}

// Runs `code` on a runtime of its own, with the `simple` tools.
run :: proc(code: string, limits := codemode.DEFAULT_LIMITS, bindings_json := "") -> codemode.Outcome {
	r := codemode.create(TOOLS, {call = simple}, limits)
	defer codemode.destroy(r)
	return codemode.execute(r, code, bindings_json = bindings_json)
}

@(test)
a_program_returns_its_value_and_logs :: proc(t: ^testing.T) {
	outcome := run(`console.log("one"); console.log("two", 2); return { n: [1, null], s: "é🙂\u0000" }`)
	defer codemode.destroy_outcome(outcome)

	expect_value(t, outcome, `{"n":[1,null],"s":"é🙂\u0000"}`)
	testing.expect_value(t, len(outcome.logs), 2)
	testing.expect_value(t, outcome.logs[0], "one")
	testing.expect_value(t, outcome.logs[1], "two 2")
}

@(test)
undefined_is_null_and_empty_strings_survive :: proc(t: ^testing.T) {
	nothing := run(`return undefined`)
	defer codemode.destroy_outcome(nothing)
	expect_value(t, nothing, "null")

	empty := run(`console.log(""); return await tools.echo({ v: "" })`)
	defer codemode.destroy_outcome(empty)
	expect_value(t, empty, `""`)
	testing.expect_value(t, len(empty.logs), 1)
	testing.expect_value(t, empty.logs[0], "")
}

@(test)
a_program_calls_tools :: proc(t: ^testing.T) {
	outcome := run(`
		const sum = await tools.add({ a: 1, b: 2 })
		return [sum, await tools.add({ a: sum, b: 0.5 }), await tools.echo({ v: { deep: ["é"] } })]`)
	defer codemode.destroy_outcome(outcome)

	expect_value(t, outcome, `[3,3.5,{"deep":["é"]}]`)
}

@(test)
a_tool_failure_is_an_error_the_program_can_catch :: proc(t: ^testing.T) {
	caught := run(`try { await tools.fail({ reason: "no" }) } catch (e) { return [e instanceof Error, e.message] }`)
	defer codemode.destroy_outcome(caught)
	expect_value(t, caught, `[true,"no"]`)

	uncaught := run(`console.log("before"); await tools.fail({ reason: "no money" })`)
	defer codemode.destroy_outcome(uncaught)
	message := expect_error(t, uncaught, "ExecutionFailure")
	testing.expectf(t, strings.contains(message, "no money"), "%q", message)
	testing.expect_value(t, len(uncaught.logs), 1)
}

@(test)
a_program_that_does_not_parse_fails :: proc(t: ^testing.T) {
	outcome := run(`return (`)
	defer codemode.destroy_outcome(outcome)
	_ = expect_error(t, outcome, "ParseError")
}

@(test)
bad_json_from_the_host_is_an_error_not_a_crash :: proc(t: ^testing.T) {
	r := codemode.create({"broken", "unmarshalable"}, {call = proc(_: rawptr, call: codemode.Call) {
			if call.name == "broken" {
				codemode.reply_json(call, "{nope")
			} else {
				codemode.reply(call, rawptr(nil))
			}
		}})
	defer codemode.destroy(r)

	outcome := codemode.execute(r, `
		const message = (p) => p.then(() => "no error", (e) => e.message)
		return [await message(tools.broken({})), await message(tools.unmarshalable({}))]`)
	defer codemode.destroy_outcome(outcome)
	testing.expect_value(t, outcome.error, nil)
	testing.expectf(t, strings.contains(outcome.value_json, "tool returned invalid JSON"), "%s", outcome.value_json)
	testing.expectf(t, strings.contains(outcome.value_json, "the result of unmarshalable can't"), "%s", outcome.value_json)

	bindings := codemode.execute(r, `return 1`, bindings_json = "[1]")
	defer codemode.destroy_outcome(bindings)
	_ = expect_error(t, bindings, "ExecutionFailure")
}

@(test)
bindings_are_read_only_globals :: proc(t: ^testing.T) {
	outcome := run(
		`try { inputs = 1 } catch (e) { console.log(e.name) } return inputs.items.length + inputs.offset`,
		bindings_json = `{"inputs":{"items":[1,2,3],"offset":10}}`,
	)
	defer codemode.destroy_outcome(outcome)
	expect_value(t, outcome, "13")
	testing.expect_value(t, outcome.logs[0], "TypeError")
}

// ---------- Limits ----------

@(test)
each_limit_ends_the_run_with_its_own_kind :: proc(t: ^testing.T) {
	SPIN :: `while (true) {}`
	cases := []struct {
		kind, code: string,
		limits:     codemode.Limits,
	} {
		{"TimeoutExceeded", SPIN, {timeout = 30 * time.Millisecond}},
		{"TimeoutExceeded", SPIN, {timeout = 30 * time.Millisecond, clock = .Thread_CPU}},
		// Not no limit.
		{"TimeoutExceeded", SPIN, {timeout = time.Microsecond}},
		{"SliceExceeded", SPIN, {slice = 30 * time.Millisecond}},
		{"StepExceeded", SPIN, {max_steps = 10_000}},
		{"MemoryLimitExceeded", `const a = []; while (true) a.push("x".repeat(1000) + a.length)`, {max_heap_bytes = 2_000_000}},
		{"ToolCallLimitExceeded", `await tools.add({ a: 1, b: 1 }); await tools.add({ a: 1, b: 1 })`, {max_tool_calls = 1}},
	}
	for c in cases {
		outcome := run(c.code, c.limits)
		defer codemode.destroy_outcome(outcome)
		_ = expect_error(t, outcome, c.kind)
	}
}

@(test)
a_call_never_answered_ends_at_the_timeout :: proc(t: ^testing.T) {
	kept: codemode.Call
	r := codemode.create({"wait"}, {call = keep, data = &kept}, {timeout = 50 * time.Millisecond})
	outcome := codemode.execute(r, `await tools.wait({ v: 1 })`)
	defer codemode.destroy_outcome(outcome)
	_ = expect_error(t, outcome, "TimeoutExceeded")

	// The call is still the host's, even without the runtime.
	codemode.destroy(r)
	testing.expect_value(t, kept.args_json, `{"v":1}`)
	codemode.reply(kept, 1)
}

keep :: proc(data: rawptr, call: codemode.Call) {
	(^codemode.Call)(data)^ = call
}

@(test)
determinism_repeats_randomness_and_the_clock :: proc(t: ^testing.T) {
	CODE :: `return [Date.now(), Math.random(), Math.random()]`
	draw :: proc(seed: u64) -> codemode.Outcome {
		r := codemode.create({}, {call = simple}, determinism = codemode.Determinism{seed, 1_700_000_000_123})
		defer codemode.destroy(r)
		return codemode.execute(r, CODE)
	}
	first, again, other := draw(7), draw(7), draw(8)
	defer codemode.destroy_outcome(first)
	defer codemode.destroy_outcome(again)
	defer codemode.destroy_outcome(other)

	testing.expect(t, strings.has_prefix(first.value_json, "[1700000000123,"))
	testing.expect_value(t, again.value_json, first.value_json)
	testing.expect(t, other.value_json != first.value_json)
}

// ---------- Threads ----------

@(test)
calls_answered_from_other_threads_run_at_the_same_time :: proc(t: ^testing.T) {
	N :: 8
	Host :: struct {
		all_running: sync.Barrier,
		threads:     [dynamic]^thread.Thread,
	}
	host: Host
	sync.barrier_init(&host.all_running, N)
	defer delete(host.threads)

	Work :: struct {
		host: ^Host,
		call: codemode.Call,
	}
	r := codemode.create({"slow"}, {data = &host, call = proc(data: rawptr, call: codemode.Call) {
			host := (^Host)(data)
			append(&host.threads, thread.create_and_start_with_poly_data(Work{host, call}, proc(work: Work) {
				// Passed only once every call is in flight: one at a time, the run would time out.
				sync.barrier_wait(&work.host.all_running)
				codemode.reply_json(work.call, field(work.call.args_json, "v"))
				free_all(context.temp_allocator)
			}))
		}})
	defer codemode.destroy(r)

	outcome := codemode.execute(r, `return await Promise.all([0,1,2,3,4,5,6,7].map((v) => tools.slow({ v })))`)
	defer codemode.destroy_outcome(outcome)
	for worker in host.threads {
		thread.destroy(worker)
	}
	expect_value(t, outcome, "[0,1,2,3,4,5,6,7]")
}

@(test)
the_host_is_called_on_the_executing_thread_with_its_context :: proc(t: ^testing.T) {
	Seen :: struct {
		thread, calls, wrong: int,
	}
	seen := Seen {
		thread = sync.current_thread_id(),
	}
	r := codemode.create({"check"}, {data = &seen, call = proc(data: rawptr, call: codemode.Call) {
			seen := (^Seen)(data)
			seen.calls += 1
			if sync.current_thread_id() != seen.thread || context.user_index != 42 {
				seen.wrong += 1
			}
			codemode.reply(call, seen.calls)
		}})
	defer codemode.destroy(r)

	context.user_index = 42
	// Each stretch of compute is past the millisecond after which psychoscript moves it to a worker thread.
	outcome := codemode.execute(r, `
		let last
		for (let i = 0; i < 20; i++) {
			for (let j = 0; j < 100000; j++) {}
			last = await tools.check({})
		}
		return last`)
	defer codemode.destroy_outcome(outcome)
	expect_value(t, outcome, "20")
	testing.expect_value(t, seen.wrong, 0)
}

@(test)
a_tool_can_run_a_program_of_its_own :: proc(t: ^testing.T) {
	inner := codemode.create(TOOLS, {call = simple})
	defer codemode.destroy(inner)
	outer := codemode.create({"run", "add"}, {data = inner, call = proc(data: rawptr, call: codemode.Call) {
			if call.name == "add" {
				simple(nil, call)
				return
			}
			outcome := codemode.execute((^codemode.Runtime)(data), `return await tools.add({ a: 20, b: 1 })`)
			defer codemode.destroy_outcome(outcome)
			codemode.reply_json(call, outcome.value_json)
		}})
	defer codemode.destroy(outer)

	outcome := codemode.execute(outer, `
		const [a, b] = await Promise.all([tools.run({}), tools.run({})])
		return await tools.add({ a, b })`)
	defer codemode.destroy_outcome(outcome)
	expect_value(t, outcome, "42")
}

@(test)
one_runtime_runs_programs_on_several_threads :: proc(t: ^testing.T) {
	Job :: struct {
		r:       ^codemode.Runtime,
		index:   int,
		correct: bool,
	}
	r := codemode.create(TOOLS, {call = simple})
	defer codemode.destroy(r)
	jobs: [8]Job
	threads: [8]^thread.Thread
	for &job, i in jobs {
		job = {r, i, false}
		threads[i] = thread.create_and_start_with_poly_data(&job, proc(job: ^Job) {
			code := fmt.tprintf("let n = %d; for (let i = 0; i < 50; i++) n = await tools.add({{ a: n, b: 1 }}); return n", job.index)
			outcome := codemode.execute(job.r, code)
			defer codemode.destroy_outcome(outcome)
			job.correct = outcome.value_json == fmt.tprint(job.index + 50)
			free_all(context.temp_allocator)
		})
	}
	for worker, i in threads {
		thread.destroy(worker)
		testing.expectf(t, jobs[i].correct, "job %d", i)
	}
}

@(test)
abort_ends_a_run_from_another_thread_and_every_later_one :: proc(t: ^testing.T) {
	Host :: struct {
		r:       ^codemode.Runtime,
		kept:    codemode.Call,
		aborter: ^thread.Thread,
	}
	host: Host
	host.r = codemode.create({"wait"}, {data = &host, call = proc(data: rawptr, call: codemode.Call) {
			host := (^Host)(data)
			host.kept = call
			host.aborter = thread.create_and_start_with_poly_data(host.r, proc(r: ^codemode.Runtime) {
				time.sleep(20 * time.Millisecond)
				codemode.abort(r)
			})
		}}, codemode.Limits{})
	defer codemode.destroy(host.r)

	outcome := codemode.execute(host.r, `await tools.wait({})`)
	defer codemode.destroy_outcome(outcome)
	thread.destroy(host.aborter)
	_ = expect_error(t, outcome, "Aborted")
	codemode.reply(host.kept, 1)

	later := codemode.execute(host.r, `return 1`)
	defer codemode.destroy_outcome(later)
	_ = expect_error(t, later, "Aborted")
}

@(test)
call_keys_count_the_runs_calls :: proc(t: ^testing.T) {
	keys: [dynamic]string
	defer delete(keys)
	r := codemode.create({"key"}, {data = &keys, call = proc(data: rawptr, call: codemode.Call) {
			append((^[dynamic]string)(data), strings.clone(call.key, context.temp_allocator))
			codemode.reply(call, call.key)
		}})
	defer codemode.destroy(r)

	outcome := codemode.execute(r, `return [await tools.key({}), await tools.key({})]`, run_id = "order:7")
	defer codemode.destroy_outcome(outcome)
	expect_value(t, outcome, `["order:7:0","order:7:1"]`)
	testing.expect_value(t, len(keys), 2)
	testing.expect_value(t, keys[1], "order:7:1")
}
