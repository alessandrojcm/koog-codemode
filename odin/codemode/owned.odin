#+private
package codemode

import "core:crypto"
import "core:crypto/hash"
import "core:encoding/hex"
import "core:fmt"
import "core:log"
import "core:mem"
import "core:slice"
import "core:strings"
import "core:time"

// A durable run this process owns, from its claim until it finishes: what its journal holds, and what to answer calls
// with. Everything is in the run's arena.
Owned :: struct {
	durable:    Durable,
	allocator:  mem.Allocator,
	header:     Journal_Header,
	epoch:      i64,
	recorded:   map[i64]Recorded_Call,
	calls:      [dynamic]Recorded_Call,
	snapshot:   Maybe(Stored_Snapshot),
	replayed:   int,
	live:       int,
	started:    int,
}

// Claims the run for the program with `program_hash`. If it had finished, `finished` is its result and `epoch` is set.
claim_run :: proc(
	durable: Durable,
	run_id: string,
	epoch: Maybe(i64),
	program_hash, code_mode_tool: string,
	allocator: mem.Allocator,
) -> (
	owned: ^Owned,
	finished: Maybe(Result),
	at_epoch: i64,
	err: Error,
) {
	seed: [8]byte
	crypto.rand_bytes(seed[:])
	header := Journal_Header {
		run_id         = run_id,
		program_hash   = program_hash,
		random_seed    = transmute(i64)seed,
		started_at_ms  = time.time_to_unix_nano(time.now()) / 1_000_000,
		code_mode_tool = code_mode_tool,
	}
	store := durable.journal
	// Read before claiming, so that a mismatched program doesn't fence out the run's rightful owner.
	if before, claimed := (store.read(store.data, run_id, allocator) or_return).?; claimed {
		check_program(before, program_hash) or_return
	}
	journal, claim_err := store.claim(store.data, header, epoch, allocator)
	if kind, failed := kind_of(claim_err); failed {
		if kind != .Fenced_Out {
			return nil, nil, 0, claim_err
		}
		// An epoch too low for a finished run fences nobody: its result is safe to return.
		now := (store.read(store.data, run_id, allocator) or_return).? or_else Journal{}
		if now.result_json == nil {
			return nil, nil, 0, claim_err
		}
		journal = now
	}
	check_program(journal, program_hash) or_return
	if text, done := journal.result_json.?; done {
		result, ok := result_from_json(text, allocator)
		if !ok {
			return nil, nil, 0, failure(.Journal, "Program run %s's result is not one this library can read", run_id)
		}
		return nil, result, journal.epoch, nil
	}

	owned = new(Owned, allocator)
	owned.durable = durable
	owned.allocator = allocator
	owned.header = journal.header
	owned.epoch = journal.epoch
	owned.recorded.allocator = allocator
	owned.calls.allocator = allocator
	for call, i in journal.calls {
		if call.delivery_index != i64(i) || call.call_index in owned.recorded {
			return nil, nil, 0, failure(.Journal, "Program run %s's journal is corrupt", run_id)
		}
		owned.recorded[call.call_index] = call
		append(&owned.calls, call)
	}
	owned.snapshot = latest_snapshot(owned)
	return owned, nil, owned.epoch, nil
}

check_program :: proc(journal: Journal, program_hash: string) -> Error {
	if journal.header.program_hash == program_hash {
		return nil
	}
	return failure(
		.Program_Mismatch,
		"Program run %s was journaled for another program, other tools or other inputs, so its journal can't answer this one",
		journal.header.run_id,
	)
}

// Which of the journals a run id has had this is. A run deleted and run again gets a new one, so its call keys differ
// from the deleted run's.
generation :: proc(header: Journal_Header) -> string {
	return fmt.tprintf("%016x", u64(header.random_seed))
}

// Appends a live call's result, and returns its delivery index once it is durable.
record :: proc(owned: ^Owned, call_index: i64, tool, args_json: string, answer: Answer) -> (index: u64, err: Error) {
	call := Recorded_Call{call_index, i64(len(owned.calls)), tool, args_json, answer}
	store := owned.durable.journal
	store.record_call(store.data, owned.header.run_id, owned.epoch, call) or_return
	append(&owned.calls, call)
	owned.live += 1
	return u64(call.delivery_index), nil
}

// Records the run's result, then deletes its snapshots.
complete_run :: proc(owned: ^Owned, result: Result) -> Error {
	store := owned.durable.journal
	text := result_to_json(result, context.temp_allocator)
	store.complete(store.data, owned.header.run_id, owned.epoch, text) or_return
	if snapshots, ok := owned.durable.snapshots.?; ok {
		if err := snapshots.delete(snapshots.data, owned.header.run_id); err != nil {
			could_not(owned, "delete its snapshots", err)
		}
	}
	return nil
}

diverged :: proc(owned: ^Owned, call_index: i64, format: string, args: ..any) -> Failure {
	return failure(
		.Replay_Diverged,
		"The replay of program run %s diverged from its journal at call %d: %s",
		owned.header.run_id,
		call_index,
		fmt.tprintf(format, ..args),
	)
}

native_divergence :: proc(owned: ^Owned, divergence: Divergence) -> Failure {
	index :: proc(owned: ^Owned, delivery: u64) -> i64 {
		return owned.calls[delivery].call_index if delivery < u64(len(owned.calls)) else -1
	}
	switch d in divergence {
	case Stalled:
		return diverged(
			owned,
			index(owned, d.waiting_for),
			"the replay stalled: the journal delivered this call's result as result %d, but the program never made the " +
			"call, so no later result can reach it",
			d.waiting_for,
		)
	case Repeated:
		return diverged(
			owned,
			index(owned, d.seq),
			"result %d, this call's, was answered again after the program had received it",
			d.seq,
		)
	}
	return diverged(owned, -1, "for no reason given")
}

// Saves a snapshot; a failure is only logged.
put_snapshot :: proc(owned: ^Owned, snapshot: Stored_Snapshot) {
	store := owned.durable.snapshots.?
	if err := store.put(store.data, snapshot); err != nil {
		could_not(owned, "save a snapshot", err)
	}
}

// A snapshot covers at least one result, so an empty journal has none worth reading.
latest_snapshot :: proc(owned: ^Owned) -> Maybe(Stored_Snapshot) {
	store, has_store := owned.durable.snapshots.?
	if !has_store || len(owned.calls) == 0 {
		return nil
	}
	build := snapshot_build()
	latest, err := store.latest(store.data, owned.header.run_id, build, owned.allocator)
	if err != nil {
		could_not(owned, "read its latest snapshot", err)
		return nil
	}
	snapshot := latest.? or_else Stored_Snapshot{}
	if latest == nil {
		return nil
	}
	switch {
	case snapshot.run_id != owned.header.run_id:
		replay_from_start(owned, fmt.tprintf("its snapshot belongs to program run %s", snapshot.run_id))
	case snapshot.build != build:
		replay_from_start(owned, fmt.tprintf("its snapshot was written by another build, %s", snapshot.build))
	case snapshot.delivered < 1:
		replay_from_start(owned, "its snapshot covers no results")
	case snapshot.delivered > u64(len(owned.calls)):
		replay_from_start(
			owned,
			fmt.tprintf("its snapshot covers %d results, more than the journal holds", snapshot.delivered),
		)
	case:
		return snapshot
	}
	return nil
}

replay_from_start :: proc(owned: ^Owned, reason: string) {
	log.warnf("Program run %s replays its journal from the start: %s", owned.header.run_id, reason)
}

could_not :: proc(owned: ^Owned, what: string, err: Error) {
	f := err.(Failure)
	log.warnf("Program run %s could not %s and carries on: %s", owned.header.run_id, what, failure_message(&f))
}

// SHA-256 of what a replay must find unchanged: the program, its tools' names and parameters (names, types, whether
// required) and its inputs' values. Descriptions and result types are left out, and no order counts, so rewording a
// tool's documentation doesn't strand its runs.
program_hash :: proc(code: string, tools: []Tool, inputs: string) -> string {
	b := strings.builder_make(context.temp_allocator)
	strings.write_string(&b, `{"program":`)
	write_json_string(&b, code)
	strings.write_string(&b, `,"tools":{`)
	sorted := slice.clone(tools, context.temp_allocator)
	slice.sort_by(sorted, proc(a, b: Tool) -> bool {return a.name < b.name})
	for t, i in sorted {
		strings.write_string(&b, "," if i > 0 else "")
		write_json_string(&b, t.name)
		strings.write_string(&b, ":")
		hash_type(&b, t.params)
	}
	fmt.sbprintf(&b, `}},"inputs":%s}}`, inputs if inputs != "" else "null")
	digest := hash.hash(.SHA256, strings.to_string(b), context.temp_allocator)
	text, _ := hex.encode(digest, context.temp_allocator)
	return string(text)
}

hash_type :: proc(b: ^strings.Builder, type: typeid) {
	inner, optional := maybe_of(type)
	if optional {
		strings.write_string(b, "?")
		hash_type(b, inner)
		return
	}
	texts := make([dynamic]string, context.temp_allocator)
	switch shape in shape_of(type) {
	case Scalar:
		fmt.sbprint(b, shape)
		return
	case List:
		strings.write_string(b, "list ")
		hash_type(b, shape.item)
		return
	case Dictionary:
		strings.write_string(b, "map ")
		hash_type(b, shape.value)
		return
	case Names:
		strings.write_string(b, "enum")
		for name in shape {
			append(&texts, quote(name))
		}
	case Either:
		strings.write_string(b, "union")
		for variant in shape {
			text := strings.builder_make(context.temp_allocator)
			hash_type(&text, variant.id)
			append(&texts, strings.to_string(text))
		}
	case Object:
		for field in fields_of(type) {
			text := strings.builder_make(context.temp_allocator)
			write_json_string(&text, field.name)
			strings.write_string(&text, "?:" if field.optional else ":")
			hash_type(&text, field.type)
			append(&texts, strings.to_string(text))
		}
	}
	slice.sort(texts[:])
	fmt.sbprintf(b, "{{%s}}", strings.join(texts[:], ",", context.temp_allocator))
}
