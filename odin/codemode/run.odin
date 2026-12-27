package codemode

import "base:runtime"
import "core:fmt"
import "core:mem"
import "core:mem/virtual"
import "core:slice"
import "core:strconv"
import "core:strings"
import "core:sync"
import "core:thread"
import "core:unicode/utf8"

// Makes program runs durable: a run that died with its process or machine resumes instead of repeating its tool calls.
//
// Each tool result is appended to the run's journal before the program receives it. Running the same program under the
// same session and call id again replays the journal: journaled calls get their recorded results, in the recorded order,
// without the tools running; the first call with no record, and every one after it, runs. A finished run returns its
// recorded result. `Math.random`, `crypto` and `Date.now` give the same values again, and `Date.now` doesn't advance.
//
// A call in flight when a run died is made again with the same `Program_Call.key`, so a tool with side effects must
// dedupe on it: see `once`. Something has to notice the death and run the session again: see supervision.odin.
Durable :: struct {
	journal:        Journal_Store,
	// With a snapshot store, a recovery resumes from the latest snapshot and replays only the results after it. Without
	// one, or if the snapshot can't be used, it replays them all, to the same end.
	snapshots:      Maybe(Snapshot_Store),
	// Take one about every this many results; 0 is 32.
	snapshot_every: int,
}

Run_Options :: struct {
	// The conversation, and the LLM's id of this tool call: they name the run. Without them it gets a random id.
	session_id, call_id: string,
	// Makes the run durable. It then needs both ids.
	durable:             Maybe(Durable),
	// What a supervisor gave the caller, for its session id, its epoch and its `stop`.
	attempt:             Attempt,
	// What `Input`s are made from.
	input:               any,
}

// Tool calls that run at once unless `Limits.max_concurrent_tool_calls` says otherwise: each has a thread.
@(private)
MAX_TOOL_THREADS :: 256

// Runs program `code` on this thread and returns how it ended, which `destroy_result` frees. A program that failed is a
// result too, for the LLM to read. An error is what the LLM must not read: a durable run that can't go on, or a tool that
// ended the run with a `Failure`.
//
// Each tool call runs on a thread of its own, with this `context`, whose allocator must therefore be safe to use from
// several. The program ends at its timeout, but `run` returns only once the tools it started have too: see `cancelled`.
run :: proc(
	mode: Code_Mode,
	code: string,
	options := Run_Options{},
	allocator := context.allocator,
) -> (
	result: Result,
	err: Error,
) {
	check_names(mode)
	runtime.DEFAULT_TEMP_ALLOCATOR_TEMP_GUARD(ignore = allocator == context.temp_allocator)
	arena: virtual.Arena
	if virtual.arena_init_growing(&arena) != nil {
		return {}, failure(.Died, "out of memory")
	}
	defer virtual.arena_destroy(&arena)

	limits := mode.limits.? or_else DEFAULT_LIMITS
	r := Run {
		mode      = mode,
		limits    = limits,
		ctx       = context,
		allocator = virtual.arena_allocator(&arena),
		over      = {outer = options.attempt.stop},
	}
	r.calls.allocator = r.allocator
	r.waiting.allocator = r.allocator
	r.threads.allocator = r.allocator
	r.completed.allocator = r.allocator
	r.dropped.allocator = r.allocator
	r.most_running = limits.max_concurrent_tool_calls if limits.max_concurrent_tool_calls > 0 else MAX_TOOL_THREADS

	session_id := options.session_id if options.session_id != "" else options.attempt.session_id
	program := Program {
		id         = next_program_id(),
		tool       = mode_name(mode),
		code       = code,
		session_id = session_id,
		call_id    = options.call_id,
	}
	run_id := random_hex(16)
	if session_id != "" && options.call_id != "" {
		run_id = make_run_id(session_id, options.call_id, r.allocator)
	}
	r.origin = {
		run_id            = run_id,
		code_mode_tool    = program.tool,
		code_mode_call_id = options.call_id,
		program_id        = program.id,
		stop              = &r.over,
	}

	notify(mode.observer, Program_Started{program})
	in_arena: Result
	if durable, is_durable := options.durable.?; is_durable {
		in_arena, err = run_durably(&r, clean(code), durable, options)
	} else {
		in_arena, err = run_once(&r, clean(code), options)
	}
	notify(mode.observer, Program_Ended{program, in_arena, err})
	if err != nil {
		return {}, err
	}
	return clone_result(in_arena, allocator), nil
}

@(private)
Run :: struct {
	mode:         Code_Mode,
	limits:       Limits,
	ctx:          runtime.Context,
	// An arena, freed with the run. It may be used from any thread.
	allocator:    mem.Allocator,
	// What every call's `Program_Call` is made from.
	origin:       Program_Call,
	key_prefix:   string,
	native:       ^Runtime,
	// Set once the program has ended, or must.
	over:         Stop,
	most_running: int,

	// Guards what follows. One result at a time is journaled and then given to the program, which makes the journal's
	// order the order of delivery.
	mutex:        sync.Mutex,
	owned:        ^Owned,
	calls:        map[int]^Made_Call,
	// Calls waiting for one of `most_running`, from `next_waiting` on.
	waiting:      [dynamic]^Made_Call,
	next_waiting: int,
	running:      int,
	threads:      [dynamic]^thread.Thread,
	// Without a journal, the calls that completed.
	completed:    [dynamic]Completed_Call,
	// Native calls nobody will answer. They have to be all the same, to free them, once the program can't see it.
	dropped:      [dynamic]Call,
	// What is ending the run. The program must not see it, so nothing is answered from then on.
	fatal:        Error,
	saver:        ^thread.Thread,
	saving:       bool,
	// The latest snapshot taken while another was being saved.
	unsaved:      Maybe(Stored_Snapshot),
}

@(private)
Made_Call :: struct {
	run:       ^Run,
	index:     int,
	tool:      string,
	args_json: string,
	native:    Call,
	answered:  bool,
	answer:    Answer,
	seq:       Maybe(u64),
}

// Outside durable mode each execution draws a generation, so that no call key repeats even if a run id does.
@(private)
run_once :: proc(r: ^Run, code: string, options: Run_Options) -> (result: Result, err: Error) {
	inputs := inputs_json(r.mode, options.input) or_return
	r.key_prefix = fmt.aprintf("%s:%s", r.origin.run_id, random_hex(8), allocator = r.allocator)
	start_native(r, nil)
	defer destroy(r.native)
	outcome := execute(r.native, code, r.key_prefix, bindings(inputs), r.allocator)
	finish_tools(r)
	if r.fatal != nil {
		return {}, r.fatal
	}
	return program_result(r, outcome), nil
}

@(private)
run_durably :: proc(r: ^Run, code: string, durable: Durable, options: Run_Options) -> (result: Result, err: Error) {
	report := Run_Report {
		program_id = r.origin.program_id,
		run_id     = r.origin.run_id,
	}
	defer {
		report.err = err
		notify(r.mode.observer, report)
	}
	if options.call_id == "" || (options.session_id == "" && options.attempt.session_id == "") {
		return {}, failure(
			.Setup,
			"a durable run needs a session id and a call id, the LLM's id of the %s call: without them it would have no " +
			"stable run id",
			r.origin.code_mode_tool,
		)
	}
	inputs := inputs_json(r.mode, options.input) or_return
	owned, finished, epoch := claim_run(
		durable,
		r.origin.run_id,
		options.attempt.epoch,
		program_hash(code, r.mode.tools, inputs),
		r.origin.code_mode_tool,
		r.allocator,
	) or_return
	report.epoch = epoch
	if recorded, done := finished.?; done {
		report.returned_recorded_result = true
		return recorded, nil
	}
	defer {
		report.replayed = owned.replayed
		report.live = owned.live
		report.unjournaled = owned.started - owned.live
	}

	r.owned = owned
	r.key_prefix = fmt.aprintf("%s:%s", r.origin.run_id, generation(owned.header), allocator = r.allocator)
	start_native(r, Determinism{u64(owned.header.random_seed), owned.header.started_at_ms})
	defer destroy(r.native)
	native := Durable_Options {
		journaled = u64(len(owned.calls)),
	}
	if durable.snapshots != nil {
		native.snapshot_every = u64(durable.snapshot_every) if durable.snapshot_every > 0 else 32
		native.sink = {on_run_snapshot, r}
	}
	if snapshot, ok := owned.snapshot.?; ok {
		native.resume = snapshot.snapshot
	}
	outcome := execute_durable(r.native, code, r.key_prefix, native, bindings(inputs), r.allocator)
	finish_tools(r)

	switch start in outcome.start {
	case From_Start:
	case From_Snapshot:
		report.resumed_from_snapshot = start.delivered
	case Snapshot_Rejected:
		replay_from_start(owned, fmt.tprintf("its snapshot %s", start.reason))
	}
	err = r.fatal
	if err == nil && outcome.divergence != nil {
		err = native_divergence(owned, outcome.divergence)
	}
	// No save may come after the snapshots of a finished run are deleted. If the run stops unfinished, its recovery can
	// use the latest one.
	if r.saver != nil {
		thread.destroy(r.saver)
	}
	if snapshot, ok := r.unsaved.?; ok && err != nil {
		put_snapshot(owned, snapshot)
	}
	if err != nil {
		return {}, err
	}
	result = program_result(r, outcome.outcome)
	complete_run(owned, result) or_return
	return result, nil
}

@(private)
start_native :: proc(r: ^Run, determinism: Maybe(Determinism)) {
	names := make([]string, len(r.mode.tools), context.temp_allocator)
	for t, i in r.mode.tools {
		names[i] = t.name
	}
	r.native = create(names, {on_program_call, r}, r.limits, determinism, r.allocator)
}

@(private)
bindings :: proc(inputs: string) -> string {
	return fmt.tprintf(`{{"inputs":%s}}`, inputs) if inputs != "" else ""
}

@(private)
program_result :: proc(r: ^Run, outcome: Outcome) -> Result {
	error, failed := outcome.error.?
	if !failed {
		return Success{outcome.value_json, outcome.logs}
	}
	calls := r.completed[:]
	if r.owned != nil {
		calls = completed_calls(r.owned.calls[:], r.allocator)
	}
	return Program_Failure {
		kind = error.kind,
		message = strings.clone(list_tools(error.message, r.mode.tools), r.allocator),
		limit = strings.clone(describe_limit(r.limits, error.kind), r.allocator),
		logs = outcome.logs,
		calls = calls,
	}
}

@(private)
completed_calls :: proc(calls: []Recorded_Call, allocator: mem.Allocator) -> []Completed_Call {
	completed := make([]Completed_Call, len(calls), allocator)
	for call, i in calls {
		completed[i] = {call.tool, call.args_json, call.answer}
	}
	return completed
}

// The program has ended: waits for the tools still running, whose results are dropped.
@(private)
finish_tools :: proc(r: ^Run) {
	sync.mutex_lock(&r.mutex)
	stop(&r.over)
	sync.mutex_unlock(&r.mutex)
	// Only the program's calls start threads, so there are no more.
	for t in r.threads {
		thread.destroy(t)
	}
	for _, call in r.calls {
		if !call.answered {
			reply_error(call.native, "")
		}
	}
	for call in r.dropped {
		reply_error(call, "")
	}
}

// ---------- Calls ----------

@(private)
on_program_call :: proc(data: rawptr, native: Call) {
	r := (^Run)(data)
	sync.mutex_guard(&r.mutex)
	if r.fatal == nil && stopping(r.over.outer) {
		stop_run(r, failure(.Died, "program run %s was told to stop", r.origin.run_id))
	}
	if r.fatal != nil {
		append(&r.dropped, native)
		return
	}
	index, _ := strconv.parse_int(native.key[len(r.key_prefix) + 1:], 10)

	if made, again := r.calls[index]; again {
		// Taking a snapshot drops the calls in flight, and the resumed run makes them again.
		if made.tool != native.name || made.args_json != native.args_json {
			append(&r.dropped, native)
			stop_run(
				r,
				diverged(
					r.owned,
					i64(index),
					"the call was made as %s(%s), then again as %s(%s)",
					made.tool,
					made.args_json,
					native.name,
					native.args_json,
				),
			)
		} else if made.answered {
			send(native, made.answer, made.seq)
		} else {
			append(&r.dropped, made.native)
			made.native = native
		}
		return
	}

	made := new(Made_Call, r.allocator)
	made^ = {
		run       = r,
		index     = index,
		tool      = strings.clone(native.name, r.allocator),
		args_json = strings.clone(native.args_json, r.allocator),
		native    = native,
	}
	r.calls[index] = made

	if r.owned != nil {
		if recorded, ok := r.owned.recorded[i64(index)]; ok {
			if recorded.tool != made.tool || recorded.args_json != made.args_json {
				stop_run(
					r,
					diverged(
						r.owned,
						i64(index),
						"the journal has %s(%s), the program called %s(%s)",
						recorded.tool,
						recorded.args_json,
						made.tool,
						made.args_json,
					),
				)
				return
			}
			r.owned.replayed += 1
			answer_call(made, recorded.answer, u64(recorded.delivery_index))
			return
		}
		r.owned.started += 1
	}

	switch {
	case !strings.has_prefix(made.args_json, "{"):
		// Only a durable run's calls come here with other arguments. The program sees a TypeError whatever the answer is;
		// the record gives it its place in delivery order.
		message := fmt.aprintf("tools.%s takes one object of named arguments", made.tool, allocator = r.allocator)
		call_ended(made, {message, true})
	case r.running >= r.most_running:
		append(&r.waiting, made)
	case:
		start_tool(made)
	}
}

@(private)
start_tool :: proc(made: ^Made_Call) {
	r := made.run
	r.running += 1
	t := start_thread(made, run_tools, r.ctx, r.allocator)
	if t == nil {
		r.running -= 1
		stop_run(r, failure(.Died, "no thread could be started for tools.%s", made.tool))
		return
	}
	append(&r.threads, t)
}

// Runs `made`'s tool, then those of calls that wait, one after another.
@(private)
run_tools :: proc(made: ^Made_Call) {
	r := made.run
	for made := made; made != nil; {
		call := r.origin
		call.index = made.index
		call.key = fmt.tprintf("%s:%d", r.key_prefix, made.index)
		result_json: string
		err: Tool_Error
		for t in r.mode.tools {
			if t.name == made.tool {
				result_json, err = observed_call(r.mode.observer, t, made.args_json, call)
			}
		}

		sync.mutex_lock(&r.mutex)
		if r.fatal == nil && stopping(r.over.outer) {
			err = failure(.Died, "program run %s was told to stop", r.origin.run_id)
		}
		if r.fatal == nil && !r.over.set {
			switch e in err {
			case Failure:
				stop_run(r, e)
			case string:
				call_ended(made, {strings.clone(clean(e), r.allocator), true})
			case:
				call_ended(made, {strings.clone(clean(result_json), r.allocator), false})
			}
		} else if f, ended := err.(Failure); ended && r.fatal == nil {
			// The program is over, but the tool still says that the run died.
			r.fatal = f
		}
		made = nil
		// After a failure no call may run: its effect could not be journaled.
		if r.fatal == nil && !r.over.set && r.next_waiting < len(r.waiting) {
			made = r.waiting[r.next_waiting]
			r.next_waiting += 1
		} else {
			r.running -= 1
		}
		sync.mutex_unlock(&r.mutex)
		free_all(context.temp_allocator)
	}
}

// Journals the call's result, if the run is durable, and then gives it to the program.
@(private)
call_ended :: proc(made: ^Made_Call, answer: Answer) {
	r := made.run
	if r.owned == nil {
		append(&r.completed, Completed_Call{made.tool, made.args_json, answer})
		answer_call(made, answer, nil)
		return
	}
	seq, err := record(r.owned, i64(made.index), made.tool, made.args_json, answer)
	if err != nil {
		stop_run(r, err)
		return
	}
	answer_call(made, answer, seq)
}

@(private)
answer_call :: proc(made: ^Made_Call, answer: Answer, seq: Maybe(u64)) {
	made.answered = true
	made.answer = answer
	made.seq = seq
	send(made.native, answer, seq)
}

@(private)
send :: proc(native: Call, answer: Answer, seq: Maybe(u64)) {
	if answer.failed {
		reply_error(native, answer.text, seq)
	} else {
		reply_json(native, answer.text, seq)
	}
}

// Ends the run without the program seeing why.
@(private)
stop_run :: proc(r: ^Run, err: Error) {
	r.fatal = err
	stop(&r.over)
	abort(r.native)
}

// ---------- Snapshots ----------

// Snapshots are saved one at a time, on a thread of their own; one that a newer overtakes meanwhile is dropped.
@(private)
on_run_snapshot :: proc(data: rawptr, snapshot: Snapshot) {
	r := (^Run)(data)
	sync.mutex_guard(&r.mutex)
	stored := Stored_Snapshot {
		run_id    = r.owned.header.run_id,
		build     = snapshot_build(),
		delivered = snapshot.delivered,
		bytes     = slice.clone(snapshot.bytes, r.allocator),
	}
	r.unsaved = stored
	if r.saving {
		return
	}
	if r.saver != nil {
		thread.destroy(r.saver)
	}
	r.saving = true
	r.saver = start_thread(r, save_snapshots, r.ctx, r.allocator)
	if r.saver == nil {
		r.saving = false
	}
}

@(private)
save_snapshots :: proc(r: ^Run) {
	for {
		sync.mutex_lock(&r.mutex)
		snapshot, more := r.unsaved.?
		// A finished run's snapshots are about to be deleted.
		if !more || (r.over.set && r.fatal == nil) {
			r.saving = false
			sync.mutex_unlock(&r.mutex)
			return
		}
		r.unsaved = nil
		sync.mutex_unlock(&r.mutex)
		put_snapshot(r.owned, snapshot)
	}
}

// `text`, each byte that isn't UTF-8 replaced by U+FFFD: the native library takes only UTF-8.
@(private)
clean :: proc(text: string) -> string {
	return text if utf8.valid_string(text) else strings.to_valid_utf8(text, "\uFFFD", context.temp_allocator)
}

// Starts a thread that runs `fn` with context `ctx`, but for the temporary allocator, which is the thread's own and is
// freed when it ends. Nil if none could be started; join and free it with `thread.destroy`.
start_thread :: proc(data: ^$T, $fn: proc(data: ^T), ctx: runtime.Context, allocator: mem.Allocator) -> ^thread.Thread {
	context.allocator = allocator
	return thread.create_and_start_with_poly_data(
		data,
		proc(data: ^T) {
			temp := &runtime.global_default_temp_allocator_data
			context.temp_allocator = runtime.default_temp_allocator(temp)
			// `core:thread` leaves this to threads that are given a context.
			defer runtime.default_temp_allocator_destroy(temp)
			fn(data)
		},
		init_context = ctx,
	)
}
