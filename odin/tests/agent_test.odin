package tests

import "core:fmt"
import "core:strings"
import "core:testing"

import "../codemode"
import "../contract"

@(test)
the_llm_reads_its_programs_results_until_it_answers :: proc(t: ^testing.T) {
	script := []contract.Step {
		contract.Program("throw 1"),
		contract.Program("return tools.plus({ a: 1, b: 2 })"),
		proc(request: codemode.Request) -> string {
			assert(len(request.tools) == 1 && request.tools[0].name == "run_code")
			assert(request.messages[0].role == .System && request.messages[0].content == "Calculate.")
			assert(request.messages[1].role == .User && request.messages[1].content == "1 + 2?")
			first := request.messages[3]
			assert(first.role == .Tool && first.is_error && first.tool_call_id == "call-1")
			assert(strings.has_prefix(first.content, "ExecutionFailure: "))
			return fmt.tprintf("It is %s.", contract.last_result(request))
		},
	}
	agent := codemode.Agent {
		mode = {tools = arithmetic()},
		chat = contract.scripted_chat(&script),
		system = "Calculate.",
	}
	answer, err := codemode.run_agent(agent, string("1 + 2?"))
	defer delete(answer)
	testing.expect_value(t, err, nil)
	testing.expect_value(t, answer, "It is 3.")
}

@(test)
calls_the_llm_got_wrong_are_answered_and_direct_tools_run :: proc(t: ^testing.T) {
	now :: proc(_: Nothing, call: codemode.Program_Call) -> (string, codemode.Tool_Error) {
		return call.key, nil
	}
	calls := []codemode.Tool_Call {
		{"a", "now", "{}"},
		{"b", "later", "{}"},
		{"c", "run_code", `{"program":"1"}`},
		{"d", "now", `{"x":1}`},
	}
	script := []contract.Step {
		calls,
		proc(request: codemode.Request) -> string {
			b := strings.builder_make(context.temp_allocator)
			for message in request.messages[len(request.messages) - 4:] {
				fmt.sbprintf(&b, "%s %v %s\n", message.tool_call_id, message.is_error, message.content)
			}
			return strings.to_string(b)
		},
	}
	agent := codemode.Agent {
		chat  = contract.scripted_chat(&script),
		tools = {codemode.tool("now", "The time.", now)},
	}
	answer, err := codemode.run_agent(agent, string("go"), {session_id = "s"}, context.temp_allocator)
	testing.expect_value(t, err, nil)
	expect_has(t, answer, "a false \"s:a\"\n")
	expect_has(t, answer, "b true There is no tool later. The tools are run_code, now.\n")
	expect_has(t, answer, "c true run_code takes one argument, code")
	expect_has(t, answer, "d true tools.now() was called with arguments that don't match its signature: \"x\" is not")
}

Total :: struct {
	n: int,
}

@(test)
a_typed_agent_ends_with_its_programs_value :: proc(t: ^testing.T) {
	script := []contract.Step {
		contract.Says("It is 3."),
		contract.Program("return [3]"),
		contract.Program("return { n: await tools.plus({ a: 1, b: 2 }) }"),
	}
	agent := codemode.Agent {
		mode = {tools = arithmetic()},
		chat = contract.scripted_chat(&script),
	}
	total, err := codemode.run_agent_as(Total, agent, Pair{1, 2})
	testing.expect_value(t, err, nil)
	testing.expect_value(t, total.n, 3)

	reminded := []contract.Step{contract.Says("It is 3."), contract.last_result}
	agent.chat = contract.scripted_chat(&reminded)
	agent.max_turns = 2
	_, err = codemode.run_agent_as(Total, agent, string("x"), {session_id = "s"})
	expect_kind(t, .Chat, err, "got no answer within its 2 turns")
}

Billing :: struct {
	agent:    codemode.Agent,
	attempts: int,
}

sum_session :: proc(b: ^Billing, input: string, attempt: codemode.Attempt) -> (string, codemode.Error) {
	b.attempts += 1
	return codemode.run_agent(b.agent, input, attempt, context.temp_allocator)
}

@(test)
a_supervised_session_that_died_resumes_from_its_checkpoint_and_journal :: proc(t: ^testing.T) {
	store: codemode.Memory_Store
	defer codemode.destroy_memory_store(&store)
	supervisor: codemode.Local_Supervisor
	defer codemode.destroy_local_supervisor(&supervisor)
	steps := Steps {
		die_at = 2,
		// Dies once.
		hook = proc(s: ^Steps, i: int) {
			if len(s.ran) > 3 {
				s.die_at = nil
			}
		},
	}
	defer delete(steps.ran)
	defer delete(steps.key)

	script := []contract.Step {
		contract.Program("let t = 0; for (let i = 0; i < 4; i++) t += await tools.step({ i }); return t"),
		proc(request: codemode.Request) -> string {
			return fmt.tprintf("Total %s", contract.last_result(request))
		},
	}
	b := Billing {
		agent = {
			mode = {tools = {codemode.tool("step", "", &steps, step)}},
			chat = contract.scripted_chat(&script),
			durable = codemode.Durable{journal = codemode.memory_journal_store(&store)},
			checkpoints = codemode.memory_checkpoint_store(&store),
		},
	}
	local := codemode.local_supervisor(&supervisor)
	output, err := codemode.supervise(local, codemode.supervised("sum", &b, sum_session), "s", string("Sum."))
	defer delete(output)
	testing.expect_value(t, err, nil)
	testing.expect_value(t, output, `"Total 60"`)
	sum := codemode.supervised("sum", &b, sum_session)
	total, unread := codemode.supervise_as(string, local, sum, "s", string("Sum."), allocator = context.temp_allocator)
	testing.expect_value(t, unread, nil)
	testing.expect_value(t, total, "Total 60")
	_, unread = codemode.supervise_as(int, local, sum, "s", string("Sum."))
	expect_kind(t, .Setup, unread, "session s's output is no int")
	testing.expect_value(t, b.attempts, 2)
	testing.expect_value(t, fmt.tprint(steps.ran), "[0, 1, 2, 2, 3]")

	// Finished, it gives its output from the checkpoint, without asking the LLM.
	none := []contract.Step{}
	b.agent.chat = contract.scripted_chat(&none)
	answer, again := codemode.run_agent(b.agent, string("Sum."), {session_id = "s"}, context.temp_allocator)
	testing.expect_value(t, again, nil)
	testing.expect_value(t, answer, "Total 60")
}

@(test)
a_typed_session_ends_with_the_recorded_value :: proc(t: ^testing.T) {
	store: codemode.Memory_Store
	defer codemode.destroy_memory_store(&store)
	script := []contract.Step{contract.Program("return 3")}
	agent := codemode.Agent {
		chat = contract.scripted_chat(&script),
		durable = codemode.Durable{journal = codemode.memory_journal_store(&store)},
		checkpoints = codemode.memory_checkpoint_store(&store),
	}
	for _ in 0 ..< 2 {
		n, err := codemode.run_agent_as(int, agent, string("x"), {session_id = "s"})
		testing.expect_value(t, err, nil)
		testing.expect_value(t, n, 3)
	}
}

@(test)
an_attempt_that_was_taken_over_cannot_go_on :: proc(t: ^testing.T) {
	store: codemode.Memory_Store
	defer codemode.destroy_memory_store(&store)
	taken: codemode.Checkpoint_Store
	taken = codemode.memory_checkpoint_store(&store)
	take :: proc(store: ^codemode.Checkpoint_Store, _: Nothing, call: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		_, _ = store.claim(store.data, "s", 2, context.temp_allocator)
		return 1, nil
	}
	script := []contract.Step{contract.Program("return tools.take({})"), contract.Says("never")}
	agent := codemode.Agent {
		mode = {tools = {codemode.tool("take", "", &taken, take)}},
		chat = contract.scripted_chat(&script),
		durable = codemode.Durable{journal = codemode.memory_journal_store(&store)},
		checkpoints = taken,
	}
	_, err := codemode.run_agent(agent, string("x"), {session_id = "s", number = 1, epoch = 1})
	expect_kind(t, .Fenced_Out, err)
}

@(test)
a_durable_agent_that_could_not_recover_fails_at_once :: proc(t: ^testing.T) {
	store: codemode.Memory_Store
	defer codemode.destroy_memory_store(&store)
	supervisor: codemode.Local_Supervisor
	defer codemode.destroy_local_supervisor(&supervisor)
	call := codemode.Tool_Call{"", "run_code", `{"code":"return 1"}`}
	repeated := codemode.Tool_Call{"same", "run_code", `{"code":"return 1"}`}
	scripts := [][]contract.Step{{[]codemode.Tool_Call{call}}, {[]codemode.Tool_Call{repeated}, []codemode.Tool_Call{repeated}}}
	b: Billing
	b.agent.durable = codemode.Durable {
		journal = codemode.memory_journal_store(&store),
	}
	_, err := codemode.run_agent(b.agent, string("x"))
	expect_kind(t, .Setup, err)
	b.agent.checkpoints = codemode.memory_checkpoint_store(&store)
	for &script, i in scripts {
		b.agent.chat = contract.scripted_chat(&script)
		b.attempts = 0
		_, err = codemode.supervise(
			codemode.local_supervisor(&supervisor),
			codemode.supervised("a", &b, sum_session),
			fmt.tprintf("s%d", i),
			string("x"),
		)
		expect_kind(t, .Session_Failed, err, "a durable agent needs tool-call ids")
		testing.expect_value(t, b.attempts, 1)
	}
}
