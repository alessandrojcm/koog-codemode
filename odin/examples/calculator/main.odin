// Runs one program that calls three tools at the same time, each on a thread of its own, then two more. The program
// stands in for one an LLM would write.
package main

import "core:encoding/json"
import "core:fmt"
import "core:os"
import "core:thread"
import "core:time"

import "../../codemode"

PROGRAM :: `
	const [left, right, divisor] = await Promise.all([
	  tools.plus({ a: 10, b: 20 }),
	  tools.plus({ a: 5, b: 5 }),
	  tools.minus({ a: 2, b: 11 }),
	])
	const product = await tools.multiply({ a: left, b: right })
	console.log("product:", product)
	return tools.divide({ a: product, b: divisor })`

// Starts each call on a thread that cleans up after itself, and returns at once so that the program goes on.
start :: proc(_: rawptr, call: codemode.Call) {
	thread.create_and_start_with_poly_data(call, calculate, self_cleanup = true)
}

calculate :: proc(call: codemode.Call) {
	defer free_all(context.temp_allocator)
	args: struct {
		a, b: f64,
	}
	if err := json.unmarshal_string(call.args_json, &args, allocator = context.temp_allocator); err != nil {
		codemode.reply_error(call, fmt.tprintf("%s takes two numbers, a and b", call.name))
		return
	}
	time.sleep(100 * time.Millisecond) // a slow service
	switch call.name {
	case "plus":
		codemode.reply(call, args.a + args.b)
	case "minus":
		codemode.reply(call, args.a - args.b)
	case "multiply":
		codemode.reply(call, args.a * args.b)
	case "divide":
		if args.b == 0 {
			codemode.reply_error(call, "can't divide by zero")
			return
		}
		codemode.reply(call, args.a / args.b)
	}
}

main :: proc() {
	r := codemode.create({"plus", "minus", "multiply", "divide"}, {call = start})
	defer codemode.destroy(r)

	began := time.tick_now()
	outcome := codemode.execute(r, PROGRAM)
	defer codemode.destroy_outcome(outcome)
	for line in outcome.logs {
		fmt.println("console:", line)
	}
	if error, failed := outcome.error.?; failed {
		fmt.eprintfln("%s: %s", error.kind, error.message)
		os.exit(1)
	}
	took := time.duration_milliseconds(time.tick_since(began))
	fmt.printfln("result: %s, from 5 calls of 100 ms in %.0f ms", outcome.value_json, took)
}
