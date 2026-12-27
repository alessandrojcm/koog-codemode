package tests

import "core:slice"
import "core:strings"
import "core:testing"
import "core:thread"
import "core:time"

import "../codemode"

// Adds up ten tool results, one after another.
SUM :: `
	let sum = 0
	for (let i = 0; i < 10; i++) sum += await tools.next({ i })
	return sum`

// A journal in memory, as a host of durable runs keeps: each call's result under its key, in delivery order.
Journal :: struct {
	seqs:      map[string]u64,
	// How many calls ran the tool, rather than being answered from the journal.
	ran:       int,
	snapshots: [dynamic]codemode.Snapshot,
	// Answers every call with this `seq`, breaking the contract.
	broken:    Maybe(u64),
	// How long each call takes: a snapshot is asked for from another thread, and a fast run may end first.
	delay:     time.Duration,
}

destroy_journal :: proc(journal: ^Journal) {
	for key in journal.seqs {
		delete(key)
	}
	delete(journal.seqs)
	for snapshot in journal.snapshots {
		delete(snapshot.bytes)
	}
	delete(journal.snapshots)
}

journaled :: proc(data: rawptr, call: codemode.Call) {
	journal := (^Journal)(data)
	if seq, broken := journal.broken.?; broken {
		codemode.reply(call, 1, seq)
		return
	}
	time.sleep(journal.delay)
	seq, known := journal.seqs[call.key]
	if !known {
		seq = u64(len(journal.seqs))
		journal.seqs[strings.clone(call.key)] = seq
		journal.ran += 1
	}
	codemode.reply(call, 1, seq)
}

save :: proc(data: rawptr, snapshot: codemode.Snapshot) {
	journal := (^Journal)(data)
	append(&journal.snapshots, codemode.Snapshot{snapshot.delivered, slice.clone(snapshot.bytes)})
}

run_durable :: proc(journal: ^Journal, code: string, options: codemode.Durable_Options) -> codemode.Durable_Outcome {
	r := codemode.create({"next"}, {journaled, journal}, determinism = codemode.Determinism{1, 0})
	defer codemode.destroy(r)
	options := options
	options.journaled = u64(len(journal.seqs))
	return codemode.execute_durable(r, code, "run", options)
}

@(test)
a_durable_run_takes_snapshots_and_resumes_from_one :: proc(t: ^testing.T) {
	journal := Journal {
		delay = 5 * time.Millisecond,
	}
	defer destroy_journal(&journal)

	first := run_durable(&journal, SUM, {snapshot_every = 3, sink = {save, &journal}})
	defer codemode.destroy_durable_outcome(first)
	expect_value(t, first, "10")
	testing.expect_value(t, first.start, codemode.From_Start{})
	testing.expect_value(t, first.divergence, nil)
	testing.expect_value(t, len(first.snapshot_failures), 0)
	testing.expect(t, first.snapshots_taken > 0)
	testing.expect_value(t, first.snapshots_taken, u64(len(journal.snapshots)))
	testing.expect_value(t, journal.ran, 10)

	snapshot := journal.snapshots[0]
	resumed := run_durable(&journal, SUM, {resume = snapshot})
	defer codemode.destroy_durable_outcome(resumed)
	expect_value(t, resumed, "10")
	testing.expect_value(t, resumed.start, codemode.From_Snapshot{snapshot.delivered})
	testing.expect_value(t, resumed.snapshots_taken, 0)
	testing.expect_value(t, journal.ran, 10)
}

@(test)
a_replay_is_answered_from_the_journal :: proc(t: ^testing.T) {
	journal: Journal
	defer destroy_journal(&journal)
	first := run_durable(&journal, SUM, {})
	defer codemode.destroy_durable_outcome(first)
	again := run_durable(&journal, SUM, {})
	defer codemode.destroy_durable_outcome(again)

	expect_value(t, again, "10")
	testing.expect_value(t, journal.ran, 10)
}

@(test)
a_snapshot_that_can_not_be_resumed_is_rejected :: proc(t: ^testing.T) {
	journal: Journal
	defer destroy_journal(&journal)
	damaged := transmute([]byte)string("not a snapshot")

	outcome := run_durable(&journal, SUM, {resume = codemode.Snapshot{3, damaged}})
	defer codemode.destroy_durable_outcome(outcome)
	expect_value(t, outcome, "10")
	rejected, ok := outcome.start.(codemode.Snapshot_Rejected)
	testing.expect(t, ok)
	testing.expect_value(t, rejected.reason, "the bytes are not a code mode snapshot")
}

@(test)
a_replay_that_diverges_ends :: proc(t: ^testing.T) {
	stalled := Journal {
		broken = 5,
	}
	// The library tells a stall from a slow tool only while it replays, so say results are journaled.
	r := codemode.create({"next"}, {journaled, &stalled})
	defer codemode.destroy(r)
	replay := codemode.execute_durable(r, SUM, "run", {journaled = 6})
	defer codemode.destroy_durable_outcome(replay)
	_ = expect_error(t, replay, "ReplayDiverged")
	testing.expect_value(t, replay.divergence, codemode.Stalled{0})

	repeated := Journal {
		broken = 0,
	}
	repeat := run_durable(&repeated, SUM, {})
	defer codemode.destroy_durable_outcome(repeat)
	_ = expect_error(t, repeat, "ReplayDiverged")
	testing.expect_value(t, repeat.divergence, codemode.Repeated{0})
}

@(test)
an_aborted_durable_run_never_calls_the_host_again :: proc(t: ^testing.T) {
	// Aborts land at every point of runs that suspend for a snapshot after each result. The host's state is gone as soon
	// as execute returns, so a callback after that would crash or be counted.
	Host :: struct {
		journal: Journal,
		over:    bool,
		late:    int,
	}
	for _ in 0 ..< 200 {
		host: Host
		r := codemode.create({"next"}, {data = &host, call = proc(data: rawptr, call: codemode.Call) {
				host := (^Host)(data)
				if host.over {
					host.late += 1
				}
				journaled(&host.journal, call)
			}}, codemode.Limits{})
		aborter := thread.create_and_start_with_poly_data(r, proc(r: ^codemode.Runtime) {
			codemode.abort(r)
		})
		outcome := codemode.execute_durable(r, `while (true) await tools.next({})`, "run", {
			snapshot_every = 1,
			sink = {save, &host.journal},
		})
		host.over = true
		_ = expect_error(t, outcome, "Aborted")
		thread.destroy(aborter)
		codemode.destroy_durable_outcome(outcome)
		codemode.destroy(r)
		testing.expect_value(t, host.late, 0)
		destroy_journal(&host.journal)
	}
}

@(test)
the_snapshot_build_names_psychoscript :: proc(t: ^testing.T) {
	testing.expect(t, strings.has_prefix(codemode.snapshot_build(), "0.10.3+"))
}
