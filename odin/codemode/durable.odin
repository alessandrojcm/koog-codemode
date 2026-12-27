package codemode

import "core:strings"

// Durable runs: the host journals each tool result with a `seq`, its place in the order results reach the program, and
// after a crash runs the program again with the same run id, answering the journaled calls from the journal.

// How `execute_durable` runs a program.
Durable_Options :: struct {
	// How many results the run's journal held when the run started.
	journaled:      u64,
	// Take a snapshot each time this many more results have reached the program; 0 is never.
	snapshot_every: u64,
	// Where snapshots go; without one, none are taken.
	sink:           Snapshot_Sink,
	// Continue from this snapshot instead of from the start, if it can be resumed here.
	resume:         Maybe(Snapshot),
}

Snapshot_Sink :: struct {
	// Takes a snapshot. `snapshot.bytes` is valid only until it returns: clone what you keep. The run waits for it. It is
	// called as `Host.call` is, on the thread and with the `context` of `execute_durable`.
	save: proc(data: rawptr, snapshot: Snapshot),
	data: rawptr,
}

// A run's state after its first `delivered` results. Only a library with the same `snapshot_build` can resume it.
Snapshot :: struct {
	delivered: u64,
	bytes:     []byte,
}

// Where a durable run started.
Run_Start :: union #no_nil {
	From_Start,
	From_Snapshot,
	Snapshot_Rejected,
}

From_Start :: struct {}

From_Snapshot :: struct {
	delivered: u64,
}

// From the start, since the snapshot was written by another build, for another program or run, or is damaged.
Snapshot_Rejected :: struct {
	reason: string,
}

// Why a replay couldn't go on. The run then ends with a `ReplayDiverged` error.
Divergence :: union {
	Stalled,
	Repeated,
}

// The run waits for result `waiting_for`, but has no call in flight and nothing left to compute.
Stalled :: struct {
	waiting_for: u64,
}

// The host answered a call with result `seq`, which the program already had.
Repeated :: struct {
	seq: u64,
}

// How a durable run ended. Free it with `destroy_durable_outcome`.
Durable_Outcome :: struct {
	using outcome:     Outcome,
	start:             Run_Start,
	// Nil unless the replay diverged.
	divergence:        Divergence,
	snapshots_taken:   u64,
	// Why snapshots that were due weren't taken. The run carried on each time.
	snapshot_failures: []string,
}

// Runs `code` as durable run `run_id`, blocking this thread until it ends. The host answers every call with a `seq`.
//
// The same call key can arrive again, since taking a snapshot drops the calls in flight and the run then makes them
// again: answer it with the same reply and `seq`, running the tool once.
execute_durable :: proc(
	r: ^Runtime,
	code: string,
	run_id: string,
	options: Durable_Options,
	bindings_json := "",
	allocator := context.allocator,
) -> Durable_Outcome {
	assert(run_id != "", "a durable run needs a run id")
	frame := Running{context, running}
	running = &frame
	defer running = frame.outer
	options := options
	run := Raw_Run{code, run_id, bindings_json}
	durability := Raw_Durability {
		journaled      = options.journaled,
		snapshot_every = options.snapshot_every,
		data           = &options.sink,
	}
	if options.sink.save != nil {
		durability.on_snapshot = on_snapshot
	}
	if snapshot, ok := options.resume.?; ok {
		durability.resume = true
		durability.resume_delivered = snapshot.delivered
		durability.resume_bytes = snapshot.bytes
	}
	raw := raw_execute_durable(r.raw, &run, &durability)
	defer outcome_free(raw)

	outcome := Durable_Outcome {
		outcome           = clone_outcome(raw, allocator),
		snapshots_taken   = raw.snapshots_taken,
		snapshot_failures = clone_strings(raw.snapshot_failures, allocator),
	}
	switch raw.start {
	case 1:
		outcome.start = From_Snapshot{raw.start_delivered}
	case 2:
		outcome.start = Snapshot_Rejected{strings.clone(raw.start_reason, allocator)}
	}
	switch raw.divergence {
	case 1:
		outcome.divergence = Stalled{raw.divergence_seq}
	case 2:
		outcome.divergence = Repeated{raw.divergence_seq}
	}
	return outcome
}

destroy_durable_outcome :: proc(outcome: Durable_Outcome, allocator := context.allocator) {
	destroy_outcome(outcome.outcome, allocator)
	if rejected, ok := outcome.start.(Snapshot_Rejected); ok {
		delete(rejected.reason, allocator)
	}
	delete_strings(outcome.snapshot_failures, allocator)
}

// The psychoscript build this library's snapshots are pinned to. Valid for as long as the program runs.
snapshot_build :: proc() -> (build: string) {
	raw_snapshot_build(&build)
	return
}

@(private)
on_snapshot :: proc "c" (data: rawptr, delivered: u64, bytes: ^[]byte) {
	context = running.ctx
	sink := (^Snapshot_Sink)(data)
	sink.save(sink.data, Snapshot{delivered, bytes^})
}
