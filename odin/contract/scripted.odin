/*
What tests of code built on `codemode` need: the contracts of its stores and supervisors, to check your own against, and
an LLM that follows a script.
*/
package contract

import "core:fmt"
import "core:mem"
import "core:strings"

import "../codemode"

// An LLM that answers from what the conversation holds, never from a network, so that a later attempt of a session gets
// the answer the script has for that point. The answer to the `n`th request is the script's `n`th step.
//
//	script := []contract.Step{contract.Program("return tools.plus({ a: 1, b: 2 })"), contract.last_result}
//	agent := codemode.Agent{mode = mode, chat = contract.scripted_chat(&script)}
Step :: union {
	Says,
	Program,
	[]codemode.Tool_Call,
	// What it says to `request`. In the temporary allocator.
	proc(request: codemode.Request) -> string,
}

// Text, which ends an agent without a typed output.
Says :: distinct string

// A program the LLM writes, as call `call-<n>` of `run_code`.
Program :: distinct string

// A step that repeats the last message.
last_result :: proc(request: codemode.Request) -> string {
	return request.messages[len(request.messages) - 1].content
}

scripted_chat :: proc(script: ^[]Step) -> codemode.Chat {
	return {
		data = script,
		ask = proc(
			data: rawptr,
			request: codemode.Request,
			allocator: mem.Allocator,
		) -> (
			response: codemode.Response,
			err: codemode.Error,
		) {
			script := (^[]Step)(data)^
			turn := 0
			for message in request.messages {
				turn += 1 if message.role == .Assistant else 0
			}
			if turn >= len(script) {
				return {}, codemode.failure(.Chat, "the script has no step %d", turn + 1)
			}
			switch step in script[turn] {
			case Says:
				response.content = strings.clone(string(step), allocator)
			case Program:
				response.tool_calls = make([]codemode.Tool_Call, 1, allocator)
				response.tool_calls[0] = {
					id             = fmt.aprintf("call-%d", turn + 1, allocator = allocator),
					name           = "run_code",
					arguments_json = codemode.program_arguments(string(step), allocator),
				}
			case []codemode.Tool_Call:
				response.tool_calls = step
			case proc(request: codemode.Request) -> string:
				response.content = strings.clone(step(request), allocator)
			}
			return response, nil
		},
	}
}
