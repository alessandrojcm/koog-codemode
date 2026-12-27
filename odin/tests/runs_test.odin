package tests

import "core:fmt"
import "core:log"
import "core:mem"
import "core:strings"
import "core:sync"
import "core:testing"
import "core:thread"
import "core:time"

import "../codemode"
import "../internal"

STEPS :: "let sum = 0; for (let i = 0; i < 6; i++) sum += await tools.step({ i }); return sum"

// The `step` tool, `i * 10`, which ends its run at step `die_at`, as if its process had died there.
Steps :: struct {
	mutex:  sync.Mutex,
	die_at: Maybe(int),
	// Runs before the step returns.
	hook:   proc(s: ^Steps, i: int),
	other:  rawptr,
	ran:    [dynamic]int,
	key:    string,
}

step :: proc(
	s: ^Steps,
	args: struct {
		i: int,
	},
	call: codemode.Program_Call,
) -> (
	int,
	codemode.Tool_Error,
) {
	sync.mutex_guard(&s.mutex)
	append(&s.ran, args.i)
	delete(s.key)
	s.key = strings.clone(call.key)
	if s.hook != nil {
		s.hook(s, args.i)
	}
	if s.die_at == args.i {
		return 0, codemode.failure(.Died, "died at step %d", args.i)
	}
	return args.i * 10, nil
}

Fixture :: struct {
	store:   codemode.Memory_Store,
	steps:   Steps,
	durable: codemode.Durable,
	reports: [dynamic]codemode.Run_Report,
}

setup :: proc(f: ^Fixture) {
	f.durable.journal = codemode.memory_journal_store(&f.store)
}

teardown :: proc(f: ^Fixture) {
	codemode.destroy_memory_store(&f.store)
	delete(f.steps.ran)
	delete(f.steps.key)
	delete(f.reports)
}

RUN :: "s:c"

// Runs `code` as run `s:c`, in the temporary allocator.
attempt :: proc(
	f: ^Fixture,
	code := STEPS,
	mode := codemode.Code_Mode{},
	epoch: Maybe(i64) = nil,
	input: any = nil,
) -> (
	codemode.Result,
	codemode.Error,
) {
	mode := mode
	tools := []codemode.Tool{codemode.tool("step", "Takes a step.", &f.steps, step)}
	if mode.tools == nil {
		mode.tools = tools
	}
	mode.observer = {
		data = f,
		on_event = proc(observer: codemode.Observer, event: codemode.Event) {
			if report, ok := event.(codemode.Run_Report); ok {
				report := report
				report.run_id = ""
				append(&(^Fixture)(observer.data).reports, report)
			}
		},
	}
	options := codemode.Run_Options {
		call_id = "c",
		durable = f.durable,
		attempt = {session_id = "s", epoch = epoch},
		input   = input,
	}
	return codemode.run(mode, code, options, context.temp_allocator)
}

expect_result :: proc(
	t: ^testing.T,
	want: string,
	result: codemode.Result,
	err: codemode.Error,
	loc := #caller_location,
) {
	testing.expect_value(t, err, nil, loc)
	testing.expect_value(t, codemode.render(result, context.temp_allocator), want, loc)
}

expect_kind :: proc(
	t: ^testing.T,
	kind: codemode.Failure_Kind,
	err: codemode.Error,
	part := "",
	loc := #caller_location,
) {
	got, failed := codemode.kind_of(err)
	testing.expectf(t, failed && got == kind, "should have failed as %v, got %v", kind, err, loc = loc)
	f := err.(codemode.Failure) or_else {}
	expect_has(t, f.message, part, loc)
}

journal :: proc(f: ^Fixture) -> codemode.Journal {
	found, _ := f.durable.journal.read(f.durable.journal.data, RUN, context.temp_allocator)
	return found.? or_else {}
}

last_report :: proc(f: ^Fixture) -> codemode.Run_Report {
	return f.reports[len(f.reports) - 1]
}

@(test)
a_run_that_died_resumes_without_repeating_what_it_journaled :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	f.steps.die_at = 4
	_, err := attempt(&f)
	expect_kind(t, .Died, err, "died at step 4")
	testing.expect_value(t, len(journal(&f).calls), 4)
	testing.expect_value(t, last_report(&f).unjournaled, 1)
	key := strings.clone(f.steps.key, context.temp_allocator)

	// The call in flight, and those after it, run; it has the same key.
	clear(&f.steps.ran)
	f.steps.die_at = nil
	f.steps.other = &key
	f.steps.hook = proc(s: ^Steps, i: int) {
		if i == 4 && s.key != (^string)(s.other)^ {
			append(&s.ran, -1)
		}
	}
	result, again := attempt(&f)
	expect_result(t, "150", result, again)
	testing.expect_value(t, fmt.tprint(f.steps.ran), "[4, 5]")
	report := last_report(&f)
	testing.expect_value(t, report.epoch, 2)
	testing.expect_value(t, report.replayed, 4)
	testing.expect_value(t, report.live, 2)
	testing.expect_value(t, report.unjournaled, 0)

	result, again = attempt(&f)
	expect_result(t, "150", result, again)
	report = last_report(&f)
	testing.expect_value(t, report.epoch, 3)
	testing.expect_value(t, report.returned_recorded_result, true)
	testing.expect_value(t, len(f.steps.ran), 2)
}

@(test)
random_numbers_and_the_clock_are_the_same_after_a_crash :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	CODE :: `const a = [Math.random(), crypto.randomUUID(), Date.now()].join();
		let same = true; try { await tools.step({ i: 0, seen: a }) } catch (e) { console.log(e.message) }
		await tools.step({ i: 1 }); return a`
	f.steps.die_at = 1
	_, err := attempt(&f, CODE)
	expect_kind(t, .Died, err)
	seen := journal(&f).calls[0].args_json
	f.steps.die_at = nil
	result, again := attempt(&f, CODE)
	testing.expect_value(t, again, nil)
	value := result.(codemode.Success).value_json
	expect_has(t, seen, value)
}

@(test)
a_race_has_the_same_winner_after_a_crash :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	Late :: struct {
		i, ms: int,
	}
	late :: proc(dies: ^bool, args: Late, call: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		time.sleep(time.Duration(args.ms) * time.Millisecond)
		if dies^ && args.i == 9 {
			return 0, codemode.failure(.Died, "")
		}
		return args.i, nil
	}
	dies := true
	mode := codemode.Code_Mode{tools = {codemode.tool("late", "", &dies, late)}}
	CODE :: `const all = [0, 1, 2].map(i => tools.late({ i, ms: 200 - i * 90 }));
		const first = await Promise.race(all); await Promise.all(all); await tools.late({ i: 9, ms: 0 }); return first`
	_, err := attempt(&f, CODE, mode)
	expect_kind(t, .Died, err)
	dies = false
	result, again := attempt(&f, CODE, mode)
	expect_result(t, "2", result, again)
	testing.expect_value(t, last_report(&f).replayed, 3)
}

@(test)
replayed_calls_count_toward_max_tool_calls :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	f.steps.die_at = 2
	_, err := attempt(&f)
	expect_kind(t, .Died, err)
	f.steps.die_at = nil
	// Limits aren't in the program hash.
	result, again := attempt(&f, STEPS, {limits = codemode.Limits{max_tool_calls = 3}})
	testing.expect_value(t, again, nil)
	failed := result.(codemode.Program_Failure)
	testing.expect_value(t, failed.kind, "ToolCallLimitExceeded")
	testing.expect_value(t, len(failed.calls), 3)
	recorded, last := attempt(&f)
	expect_result(t, codemode.render(result, context.temp_allocator), recorded, last)
}

@(test)
a_call_whose_argument_is_no_object_is_journaled_as_failed :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	CODE :: `let m; try { await tools.step('a') } catch (e) { m = e.name + ': ' + e.message };
		await tools.step({ i: 1 }); return m`
	f.steps.die_at = 1
	_, err := attempt(&f, CODE)
	expect_kind(t, .Died, err)
	refused := journal(&f).calls[0].answer
	testing.expect_value(t, refused, codemode.Answer{"tools.step takes one object of named arguments", true})
	f.steps.die_at = nil
	result, again := attempt(&f, CODE)
	expect_result(t, `"TypeError: tools.step takes one object of named arguments"`, result, again)
}

@(test)
an_owner_that_was_fenced_out_stops_and_the_program_sees_nothing :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	CODE :: "try { await tools.step({ i: 0 }) } catch { await tools.step({ i: 666 }) }; return 1"
	f.steps.other = &f
	f.steps.hook = proc(s: ^Steps, i: int) {
		f := (^Fixture)(s.other)
		_, _ = f.durable.journal.claim(f.durable.journal.data, {run_id = RUN}, 2, context.temp_allocator)
	}
	_, err := attempt(&f, CODE, epoch = 1)
	expect_kind(t, .Fenced_Out, err, "epoch 1 is fenced out: the run is at epoch 2")
	testing.expect_value(t, len(f.steps.ran), 1)
	testing.expect_value(t, last_report(&f).unjournaled, 1)

	f.steps.hook = nil
	result, again := attempt(&f, CODE, epoch = 3)
	expect_result(t, "1", result, again)
	// A finished run has nobody to fence: its result goes to an epoch that is too low, too.
	result, again = attempt(&f, CODE, epoch = 1)
	expect_result(t, "1", result, again)
}

@(test)
another_program_or_tools_or_inputs_are_rejected_without_taking_the_run :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	n := codemode.input("n", "", proc(n: int) -> int {return n})
	mode := codemode.Code_Mode{inputs = {n}}
	f.steps.die_at = 1
	_, err := attempt(&f, STEPS, mode, input = 1)
	expect_kind(t, .Died, err)
	f.steps.die_at = nil

	_, err = attempt(&f, "return 1", mode, input = 1)
	expect_kind(t, .Program_Mismatch, err)
	_, err = attempt(&f, STEPS, mode, input = 2)
	expect_kind(t, .Program_Mismatch, err)
	other := mode
	other.tools = arithmetic()
	_, err = attempt(&f, STEPS, other, input = 1)
	expect_kind(t, .Program_Mismatch, err)
	testing.expect_value(t, journal(&f).epoch, 1)

	result, again := attempt(&f, STEPS, mode, input = 1)
	expect_result(t, "150", result, again)
}

// Rewording a tool strands no run; changing what it takes does.
@(test)
the_program_hash_covers_parameters_and_not_wording_or_order :: proc(t: ^testing.T) {
	A :: struct {
		a: int,
		b: Maybe(string),
	}
	Reordered :: struct {
		b: Maybe(string) `about:"New words."`,
		a: int,
	}
	Changed :: struct {
		a: f64,
		b: Maybe(string),
	}
	first := codemode.tool("take", "", proc(_: A, _: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		return 0, nil
	})
	reworded := codemode.tool("take", "Takes it.", proc(_: Reordered, _: codemode.Program_Call) -> (f64, codemode.Tool_Error) {
		return 0, nil
	})
	changed := codemode.tool("take", "", proc(_: Changed, _: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		return 0, nil
	})
	other := codemode.tool("divide", "", divide)
	Case :: struct {
		tools: []codemode.Tool,
		same:  bool,
	}
	for c in ([]Case{{{other, reworded}, true}, {{changed, other}, false}, {{first}, false}}) {
		f: Fixture
		setup(&f)
		defer teardown(&f)
		_, err := attempt(&f, "return 1", {tools = {first, other}})
		testing.expect_value(t, err, nil)
		_, err = attempt(&f, "return 1", {tools = c.tools})
		if c.same {
			testing.expect_value(t, err, nil)
		} else {
			expect_kind(t, .Program_Mismatch, err)
		}
	}
}

// A journal store that changes what the one in `data` returns or takes.
Tampered :: struct {
	using store: codemode.Journal_Store,
	change:      proc(calls: []codemode.Recorded_Call),
}

tampered :: proc(s: ^Tampered) -> codemode.Journal_Store {
	return {
		data = s,
		read = proc(data: rawptr, run_id: string, allocator: mem.Allocator) -> (Maybe(codemode.Journal), codemode.Error) {
			s := (^Tampered)(data)
			return s.store.read(s.store.data, run_id, allocator)
		},
		claim = proc(
			data: rawptr,
			header: codemode.Journal_Header,
			epoch: Maybe(i64),
			allocator: mem.Allocator,
		) -> (
			codemode.Journal,
			codemode.Error,
		) {
			s := (^Tampered)(data)
			journal, err := s.store.claim(s.store.data, header, epoch, allocator)
			if s.change != nil && err == nil {
				s.change(journal.calls)
			}
			return journal, err
		},
		record_call = proc(data: rawptr, run_id: string, epoch: i64, call: codemode.Recorded_Call) -> codemode.Error {
			return codemode.failure(.Store, "disk full")
		},
	}
}

@(test)
a_replay_that_differs_from_its_journal_fails :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	CODE :: "for (let i = 0; i < 3; i++) await tools.step({ i })"
	f.steps.die_at = 2
	_, err := attempt(&f, CODE)
	expect_kind(t, .Died, err)

	real := f.durable.journal
	defer f.durable.journal = real
	other := Tampered{real, proc(calls: []codemode.Recorded_Call) {calls[0].args_json = `{"i":7}`}}
	f.durable.journal = tampered(&other)
	_, err = attempt(&f, CODE)
	expect_kind(
		t,
		.Replay_Diverged,
		err,
		`diverged from its journal at call 0: the journal has step({"i":7}), the program called step({"i":0})`,
	)

	// The first result to deliver is of a call the program would only make later.
	other.change = proc(calls: []codemode.Recorded_Call) {
		calls[0], calls[1] = calls[1], calls[0]
		calls[0].delivery_index, calls[0].call_index = 0, 5
		calls[1].delivery_index = 1
	}
	_, err = attempt(&f, CODE)
	expect_kind(t, .Replay_Diverged, err, "at call 5: the replay stalled")
}

@(test)
a_result_that_cannot_be_journaled_is_not_released :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	full := Tampered {
		store = f.durable.journal,
	}
	f.durable.journal = tampered(&full)
	_, err := attempt(&f)
	expect_kind(t, .Store, err, "disk full")
	testing.expect_value(t, fmt.tprint(f.steps.ran), "[0]")
}

@(test)
a_durable_run_needs_ids :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	_, err := codemode.run({}, "return 1", {durable = f.durable, session_id = "s"})
	expect_kind(t, .Setup, err)
	_, err = codemode.run({}, "return 1", {durable = f.durable, call_id = "c"})
	expect_kind(t, .Setup, err)
}

// ---------- Snapshots ----------

snapshot_of :: proc(f: ^Fixture) -> Maybe(codemode.Stored_Snapshot) {
	store := codemode.memory_snapshot_store(&f.store)
	found, _ := store.latest(store.data, RUN, codemode.snapshot_build(), context.temp_allocator)
	return found
}

@(test)
a_recovery_resumes_from_the_latest_snapshot :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	f.durable.snapshots = codemode.memory_snapshot_store(&f.store)
	f.durable.snapshot_every = 2
	f.steps.die_at = 4
	_, err := attempt(&f)
	expect_kind(t, .Died, err)
	testing.expect(t, snapshot_of(&f) != nil, "the snapshot is stored once the run has returned")

	f.steps.die_at = nil
	clear(&f.steps.ran)
	result, again := attempt(&f)
	expect_result(t, "150", result, again)
	testing.expect_value(t, fmt.tprint(f.steps.ran), "[4, 5]")
	report := last_report(&f)
	testing.expect(t, report.resumed_from_snapshot >= 2)
	testing.expect_value(t, int(report.resumed_from_snapshot) + report.replayed, 4)
	testing.expect(t, snapshot_of(&f) == nil, "a finished run's snapshots are deleted")
}

@(test)
a_call_in_flight_at_a_snapshot_runs_once :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	f.durable.snapshots = codemode.memory_snapshot_store(&f.store)
	f.durable.snapshot_every = 1
	runs: int
	slow :: proc(runs: ^int, _: Nothing, call: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		sync.atomic_add(runs, 1)
		time.sleep(200 * time.Millisecond)
		return 90, nil
	}
	mode := codemode.Code_Mode {
		tools = {codemode.tool("step", "", &f.steps, step), codemode.tool("slow", "", &runs, slow)},
	}
	CODE :: "const slow = tools.slow({}); for (let i = 0; i < 4; i++) await tools.step({ i }); return await slow"
	result, err := attempt(&f, CODE, mode)
	expect_result(t, "90", result, err)
	testing.expect_value(t, runs, 1)
	testing.expect_value(t, len(f.steps.ran), 4)
}

@(test)
a_snapshot_that_cannot_be_used_means_a_full_replay :: proc(t: ^testing.T) {
	Broken :: struct {
		answer: codemode.Stored_Snapshot,
		fails:  bool,
	}
	broken: Broken
	good := codemode.Stored_Snapshot{RUN, codemode.snapshot_build(), {2, transmute([]byte)string("junk")}}
	answers: [5]Broken
	for &a in answers {
		a.answer = good
	}
	answers[1].answer.delivered = 99
	answers[2].answer.build = "other"
	answers[3].answer.run_id = "other"
	answers[4].fails = true
	// What is logged are warnings, as they should be.
	context.logger = log.nil_logger()
	for answer in answers {
		f: Fixture
		setup(&f)
		defer teardown(&f)
		broken = answer
		f.durable.snapshots = codemode.Snapshot_Store {
			data = &broken,
			put = proc(_: rawptr, _: codemode.Stored_Snapshot) -> codemode.Error {
				return codemode.failure(.Store, "gone")
			},
			delete = proc(_: rawptr, _: string) -> codemode.Error {
				return codemode.failure(.Store, "gone")
			},
			latest = proc(
				data: rawptr,
				_, _: string,
				_: mem.Allocator,
			) -> (
				Maybe(codemode.Stored_Snapshot),
				codemode.Error,
			) {
				b := (^Broken)(data)
				if b.fails {
					return nil, codemode.failure(.Store, "gone")
				}
				return b.answer, nil
			},
		}
		f.durable.snapshot_every = 2
		f.steps.die_at = 4
		_, err := attempt(&f)
		expect_kind(t, .Died, err)
		f.steps.die_at = nil
		result, again := attempt(&f)
		expect_result(t, "150", result, again)
		testing.expect_value(t, last_report(&f).resumed_from_snapshot, 0)
		testing.expect_value(t, last_report(&f).replayed, 4)
	}
}

// ---------- Operating on runs ----------

@(test)
runs_are_listed_by_session_whatever_its_id_holds :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	sessions := []string{"a", "a:b", `a\`, `a\:b`, "a:"}
	for session_id in sessions {
		options := codemode.Run_Options {
			session_id = session_id,
			call_id    = "c",
			durable    = f.durable,
		}
		_, err := codemode.run({}, "return 1", options, context.temp_allocator)
		testing.expect_value(t, err, nil)
	}
	for session_id in sessions {
		journals, err := codemode.list_runs(f.durable, session_id)
		defer codemode.destroy_journals(journals)
		testing.expect_value(t, err, nil)
		testing.expect_value(t, len(journals), 1)
		id := codemode.make_run_id(session_id, "c", context.temp_allocator)
		testing.expect_value(t, journals[0].header.run_id, id)
		testing.expect_value(t, journals[0].header.code_mode_tool, "run_code")
		testing.expect(t, !codemode.abandoned(journals[0]))
	}
}

@(test)
an_abandoned_run_fences_out_its_owner_and_answers_the_next :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	f.steps.other = &f
	f.steps.hook = proc(s: ^Steps, i: int) {
		if i == 1 {
			f := (^Fixture)(s.other)
			did, err := codemode.abandon(f.durable, RUN, "stuck")
			assert(did && err == nil)
			did, err = codemode.abandon(f.durable, RUN)
			assert(!did && err == nil)
		}
	}
	_, err := attempt(&f)
	expect_kind(t, .Fenced_Out, err)
	testing.expect(t, codemode.abandoned(journal(&f)))
	result, again := attempt(&f, epoch = 1)
	testing.expect_value(t, again, nil)
	text := codemode.render(result, context.temp_allocator)
	expect_has(t, text, "Abandoned: stuck\n\n1 tool call completed")
	_, err = codemode.abandon(f.durable, "missing")
	expect_kind(t, .Journal, err)
}

@(test)
a_deleted_run_starts_again_under_new_keys :: proc(t: ^testing.T) {
	f: Fixture
	setup(&f)
	defer teardown(&f)
	f.durable.snapshots = codemode.memory_snapshot_store(&f.store)
	f.durable.snapshot_every = 1
	f.steps.die_at = 5
	_, err := attempt(&f)
	expect_kind(t, .Died, err)
	_, err = codemode.delete_run(f.durable, RUN)
	expect_kind(t, .Journal, err, "has not finished")
	f.steps.die_at = nil
	_, err = attempt(&f)
	testing.expect_value(t, err, nil)
	key := strings.clone(f.steps.key, context.temp_allocator)
	deleted: bool
	deleted, err = codemode.delete_run(f.durable, RUN)
	testing.expect(t, deleted && err == nil)
	deleted, err = codemode.delete_run(f.durable, RUN)
	testing.expect(t, !deleted && err == nil)
	clear(&f.steps.ran)
	_, err = attempt(&f)
	testing.expect_value(t, err, nil)
	testing.expect_value(t, len(f.steps.ran), 6)
	testing.expect(t, f.steps.key != key, "a new journal gives new call keys")

	hour := time.Hour
	ids: []string
	ids, err = codemode.delete_finished_before(f.durable, time.time_add(time.now(), -hour))
	testing.expect_value(t, len(ids), 0)
	codemode.destroy_run_ids(ids)
	ids, err = codemode.delete_finished_before(f.durable, time.time_add(time.now(), hour), "s")
	testing.expect_value(t, fmt.tprint(ids), `["s:c"]`)
	codemode.destroy_run_ids(ids)
}

@(test)
an_effect_behind_an_idempotency_store_happens_once :: proc(t: ^testing.T) {
	store: codemode.Memory_Store
	defer codemode.destroy_memory_store(&store)
	Receipt :: struct {
		number: int,
	}
	charge :: proc(count: ^int) -> (Receipt, codemode.Tool_Error) {
		count^ += 1
		if count^ == 1 {
			return {}, "no effect"
		}
		return {count^}, nil
	}
	count: int
	keyed := codemode.memory_idempotency_store(&store)
	_, err := codemode.once(keyed, "k", &count, charge)
	testing.expect_value(t, err, codemode.Tool_Error("no effect"))
	for _ in 0 ..< 2 {
		receipt, failed := codemode.once(keyed, "k", &count, charge)
		testing.expect_value(t, failed, nil)
		testing.expect_value(t, receipt.number, 2)
	}
	testing.expect_value(t, count, 2)
}

@(test)
a_run_stops_when_its_attempt_must :: proc(t: ^testing.T) {
	stop: codemode.Stop
	wait :: proc(_: Nothing, call: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		for !codemode.cancelled(call) {
			time.sleep(time.Millisecond)
		}
		return 1, nil
	}
	stopper := internal.start_thread(&stop, proc(s: ^codemode.Stop) {
			time.sleep(50 * time.Millisecond)
			codemode.stop(s)
		}, context, context.allocator)
	defer thread.destroy(stopper)
	mode := codemode.Code_Mode{tools = {codemode.tool("wait", "", wait)}}
	_, err := codemode.run(mode, "while (true) await tools.wait({})", {attempt = {stop = &stop}})
	expect_kind(t, .Died, err, "was told to stop")
}

// What made the message was the tool's thread and the run's arena, and both are gone.
@(test)
a_failures_message_is_whole_and_outlives_the_run :: proc(t: ^testing.T) {
	long := strings.repeat("why ", 1000, context.temp_allocator)
	fails :: proc(why: ^string, _: Nothing, call: codemode.Program_Call) -> (int, codemode.Tool_Error) {
		return 0, codemode.failure(.Died, "%s", why^)
	}
	mode := codemode.Code_Mode{tools = {codemode.tool("fails", "", &long, fails)}}
	_, err := codemode.run(mode, "await tools.fails({})")
	expect_kind(t, .Died, err)
	kept := codemode.clone_error(err)
	defer codemode.destroy_error(kept)
	result, _ := codemode.run(mode, "return 1")
	defer codemode.destroy_result(result)
	testing.expect_value(t, err.(codemode.Failure).message, long)
	testing.expect_value(t, kept.(codemode.Failure).message, long)
}
