// Durable code mode with stores of your own, in Redis: an agent spells a word with one call per letter, and dies in the
// third. The next attempt resumes the program from its snapshot in Redis, and the journal answers the rest.
//
// The attempt dies in this process, so the agent's checkpoints can stay in memory; across processes they need a store
// every process can reach, as the journal does.
package main

import "core:fmt"
import "core:os"
import "core:slice"
import "core:strings"
import "core:sync"
import "core:time"

import "../../codemode"
import "../../contract"
import "redis"

PROGRAM :: `const a = await tools.step({ name: "a" })
const b = await tools.step({ name: "b" })
const c = await tools.step({ name: "c" })
const d = await tools.step({ name: "d" })
return a + b + c + d`

Speller :: struct {
	agent: codemode.Agent,
	mutex: sync.Mutex,
	calls: [dynamic]string,
}

Step :: struct {
	name: string,
}

step :: proc(args: Step, call: codemode.Program_Call) -> (string, codemode.Tool_Error) {
	s := (^Speller)(call.data)
	sync.mutex_guard(&s.mutex)
	first := !slice.contains(s.calls[:], "c")
	append(&s.calls, strings.clone(args.name))
	if args.name == "c" && first {
		return "", codemode.failure(.Died, "simulated crash")
	}
	return args.name, nil
}

spell :: proc(s: ^Speller, question: string, attempt: codemode.Attempt) -> (string, codemode.Error) {
	return codemode.run_agent(s.agent, question, attempt, context.temp_allocator)
}

on_event :: proc(_: codemode.Observer, event: codemode.Event) {
	report, ok := event.(codemode.Run_Report)
	if !ok {
		return
	}
	fmt.printf("  epoch %d", report.epoch)
	if report.resumed_from_snapshot > 0 {
		fmt.printf(", resumed from the snapshot after %d results", report.resumed_from_snapshot)
	}
	fmt.printf(", %d calls replayed from the journal, %d run live", report.replayed, report.live)
	if f, failed := report.err.(codemode.Failure); failed {
		fmt.printf(", then failed: %s", codemode.failure_message(&f))
	}
	fmt.println()
}

fail :: proc(err: codemode.Error) {
	if f, failed := err.(codemode.Failure); failed {
		fmt.eprintln(codemode.failure_message(&f))
		os.exit(1)
	}
}

main :: proc() {
	address := os.get_env("REDIS_ADDRESS", context.allocator)
	connection := redis.Connection {
		address = address if address != "" else "127.0.0.1:16380",
		prefix  = "codemode-demo:",
	}
	defer redis.close(&connection)
	memory: codemode.Memory_Store
	journal := redis.journal_store(&connection)

	script := []contract.Step{contract.Program(PROGRAM), proc(request: codemode.Request) -> string {
			return fmt.tprintf("The word is %s", strings.trim(contract.last_result(request), `"`))
		}}
	s: Speller
	s.agent = {
		mode = {tools = {codemode.tool("step", "Returns its name.", step, &s)}, observer = {on_event = on_event}},
		chat = contract.scripted_chat(&script),
		durable = codemode.Durable {
			journal = journal,
			snapshots = redis.snapshot_store(&connection),
			// After every result, so that this short program shows one being used.
			snapshot_every = 1,
		},
		checkpoints = codemode.memory_checkpoint_store(&memory),
	}

	session := fmt.aprintf("demo-%d", time.time_to_unix_nano(time.now()) / 1_000_000)
	fmt.printfln("Session %s, on Redis at %s", session, connection.address)
	supervisor: codemode.Local_Supervisor
	answer, err := codemode.supervise(
		codemode.local_supervisor(&supervisor),
		codemode.supervised("speller", &s, spell),
		session,
		string("Spell the word"),
	)
	fail(err)
	fmt.printfln("Tool calls, across attempts: %s", strings.join(s.calls[:], ", "))
	fmt.printfln("Answer: %s", answer)

	run_id := codemode.make_run_id(session, "call-1")
	found, read_err := journal.read(journal.data, run_id, context.allocator)
	fail(read_err)
	stored := found.?
	fmt.printfln("In Redis, %s: epoch %d, output %s", run_id, stored.epoch, stored.result_json.? or_else "none")
	for call in stored.calls {
		fmt.printfln(
			"  seq %d: call %d %s(%s) = %s",
			call.delivery_index,
			call.call_index,
			call.tool,
			call.args_json,
			call.answer.text,
		)
	}
}
