package codemode

import "core:mem"
import "core:strings"
import "core:sync"

// A program run's journal: its header, the epoch of the owner that claimed it last, its recorded calls in delivery
// order, and the run's result once it has finished.
Journal :: struct {
	header:      Journal_Header,
	epoch:       i64,
	calls:       []Recorded_Call,
	result_json: Maybe(string),
}

// Written by the first claim and never changed. A replay reinstalls the seed and the start time, so `Math.random`,
// `crypto` and `Date.now` give the program the same values again.
Journal_Header :: struct {
	run_id:         string,
	program_hash:   string,
	random_seed:    i64,
	started_at_ms:  i64,
	code_mode_tool: string,
}

// A tool call and what the program received. Both indexes count from 0: the call's place in program order, and its
// result's in delivery order.
Recorded_Call :: struct {
	call_index:     i64,
	delivery_index: i64,
	tool:           string,
	args_json:      string,
	answer:         Answer,
}

// Where durable runs' journals live: `memory_journal_store`, the `postgres` package's, or your own.
//
// A store only keeps journals and fences owners; replay and recovery are the library's. For each run id, until `delete`:
//
// - The first claim writes the header, which never changes.
// - Every claim returns an epoch greater than any before it, so no two owners hold the same.
// - Calls are appended, never changed, and come back in delivery order. One that repeats a delivery index or a call
//   index is refused.
// - A finished journal takes no more writes, though a claim still raises its epoch.
//
// Every write is durable when its procedure returns, because the program gets a result only after that. Calls for one
// run may come from several threads and nodes at once, and the store serializes them. An error means nothing was
// written: `.Fenced_Out` when the epoch isn't current or the run has finished, `.Journal` for a run never claimed, a
// repeated index, or deleting an unfinished run, and `.Store` for the store's own.
//
// What a procedure returns is in `allocator`. `testing.journal_store_contract` checks a store against all this.
Journal_Store :: struct {
	data:                   rawptr,
	// Takes ownership: creates the journal at epoch 1, or raises its epoch, keeping its header. An `epoch` given must be
	// greater than the current one (0 for a new run). Returns the journal as it is then.
	claim:                  proc(data: rawptr, header: Journal_Header, epoch: Maybe(i64), allocator: mem.Allocator) -> (Journal, Error),
	record_call:            proc(data: rawptr, run_id: string, epoch: i64, call: Recorded_Call) -> Error,
	// Records the run's result and closes the journal.
	complete:               proc(data: rawptr, run_id: string, epoch: i64, result_json: string) -> Error,
	// Nil if the run was never claimed.
	read:                   proc(data: rawptr, run_id: string, allocator: mem.Allocator) -> (Maybe(Journal), Error),
	// The ids that start with `prefix`, in which no character is a wildcard.
	list_run_ids:           proc(data: rawptr, prefix: string, allocator: mem.Allocator) -> ([]string, Error),
	// Removes a finished run's journal. False if the run has none.
	delete:                 proc(data: rawptr, run_id: string) -> (bool, Error),
	// Removes the finished runs whose id starts with `prefix` and that started before `started_before_ms`.
	delete_finished_before: proc(data: rawptr, prefix: string, started_before_ms: i64, allocator: mem.Allocator) -> ([]string, Error),
}

// A saved state of a program after its first `delivered` results. Treat the bytes like code: an edited snapshot
// controls the resumed run.
Stored_Snapshot :: struct {
	run_id:         string,
	// Only a library with the same `snapshot_build` resumes it.
	build:          string,
	using snapshot: Snapshot,
}

// Where durable runs' snapshots live. They only save time: the journal stays the source of truth, so they need no
// fencing, and a failure here is logged and the run carries on.
Snapshot_Store :: struct {
	data:   rawptr,
	// Saves a snapshot, unless the store has one of the same run and build with as many results or more.
	put:    proc(data: rawptr, snapshot: Stored_Snapshot) -> Error,
	// The run's snapshot by `build` with the most results.
	latest: proc(data: rawptr, run_id, build: string, allocator: mem.Allocator) -> (Maybe(Stored_Snapshot), Error),
	// Removes the run's snapshots, of every build.
	delete: proc(data: rawptr, run_id: string) -> Error,
}

clone_journal :: proc(j: Journal, allocator := context.allocator) -> Journal {
	copy := Journal {
		header = clone_header(j.header, allocator),
		epoch  = j.epoch,
		calls  = make([]Recorded_Call, len(j.calls), allocator),
	}
	for call, i in j.calls {
		copy.calls[i] = clone_call(call, allocator)
	}
	if result, finished := j.result_json.?; finished {
		copy.result_json = strings.clone(result, allocator)
	}
	return copy
}

destroy_journal :: proc(j: Journal, allocator := context.allocator) {
	delete(j.header.run_id, allocator)
	delete(j.header.program_hash, allocator)
	delete(j.header.code_mode_tool, allocator)
	for call in j.calls {
		delete(call.tool, allocator)
		delete(call.args_json, allocator)
		delete(call.answer.text, allocator)
	}
	delete(j.calls, allocator)
	if result, finished := j.result_json.?; finished {
		delete(result, allocator)
	}
}

@(private)
clone_header :: proc(h: Journal_Header, allocator: mem.Allocator) -> Journal_Header {
	h := h
	h.run_id = strings.clone(h.run_id, allocator)
	h.program_hash = strings.clone(h.program_hash, allocator)
	h.code_mode_tool = strings.clone(h.code_mode_tool, allocator)
	return h
}

@(private)
clone_call :: proc(call: Recorded_Call, allocator: mem.Allocator) -> Recorded_Call {
	call := call
	call.tool = strings.clone(call.tool, allocator)
	call.args_json = strings.clone(call.args_json, allocator)
	call.answer.text = strings.clone(call.answer.text, allocator)
	return call
}

// ---------- In memory ----------

// Every store in this process's memory: runs survive the failure of whatever runs them, not the process. The zero value
// is ready to use, and must not be moved. Free it with `destroy_memory_store`.
Memory_Store :: struct {
	mutex:     sync.Mutex,
	allocator: mem.Allocator,
	runs:      map[string]^Memory_Run,
	snapshots: [dynamic]Stored_Snapshot,
	// By call key: see `once`.
	results:   map[string]string,
	sessions:  map[string]Memory_Checkpoint,
}

@(private)
Memory_Run :: struct {
	header:      Journal_Header,
	epoch:       i64,
	calls:       [dynamic]Recorded_Call,
	indexes:     map[i64]struct{},
	result_json: Maybe(string),
}

@(private)
memory_run_journal :: proc(run: ^Memory_Run) -> Journal {
	return {run.header, run.epoch, run.calls[:], run.result_json}
}

@(private)
memory_lock :: proc(data: rawptr) -> ^Memory_Store {
	s := (^Memory_Store)(data)
	sync.mutex_lock(&s.mutex)
	if s.allocator.procedure == nil {
		s.allocator = context.allocator
		s.runs.allocator = s.allocator
		s.snapshots.allocator = s.allocator
		s.results.allocator = s.allocator
		s.sessions.allocator = s.allocator
	}
	return s
}

@(private)
memory_remove :: proc(s: ^Memory_Store, run_id: string) {
	run := s.runs[run_id]
	delete_key(&s.runs, run_id)
	destroy_journal(memory_run_journal(run), s.allocator)
	delete(run.indexes)
	free(run, s.allocator)
}

destroy_memory_store :: proc(s: ^Memory_Store) {
	for _, run in s.runs {
		destroy_journal(memory_run_journal(run), s.allocator)
		delete(run.indexes)
		free(run, s.allocator)
	}
	delete(s.runs)
	for snapshot in s.snapshots {
		delete_snapshot(snapshot, s.allocator)
	}
	delete(s.snapshots)
	for key, json in s.results {
		delete(key, s.allocator)
		delete(json, s.allocator)
	}
	delete(s.results)
	for session_id, checkpoint in s.sessions {
		delete(session_id, s.allocator)
		delete(checkpoint.messages_json, s.allocator)
	}
	delete(s.sessions)
	s^ = {}
}

@(private)
delete_snapshot :: proc(snapshot: Stored_Snapshot, allocator: mem.Allocator) {
	delete(snapshot.run_id, allocator)
	delete(snapshot.build, allocator)
	delete(snapshot.bytes, allocator)
}

@(private)
clone_snapshot :: proc(snapshot: Stored_Snapshot, allocator: mem.Allocator) -> Stored_Snapshot {
	copy := snapshot
	copy.run_id = strings.clone(snapshot.run_id, allocator)
	copy.build = strings.clone(snapshot.build, allocator)
	copy.bytes = make([]byte, len(snapshot.bytes), allocator)
	mem.copy(raw_data(copy.bytes), raw_data(snapshot.bytes), len(snapshot.bytes))
	return copy
}

never_claimed :: proc(run_id: string) -> Error {
	return failure(.Journal, "Program run %s was never claimed", run_id)
}

fenced_out :: proc(run_id: string, epoch: i64, format: string, args: ..any) -> Error {
	f := failure(.Fenced_Out, "Program run %s: epoch %d is fenced out: ", run_id, epoch)
	reason := failure(.Fenced_Out, format, ..args)
	f.length += copy(f.text[f.length:], reason.text[:reason.length])
	return f
}

not_finished :: proc(run_id: string) -> Error {
	return failure(.Journal, "Program run %s has not finished; abandon it before deleting it", run_id)
}

repeated_index :: proc(run_id: string, call: Recorded_Call) -> Error {
	return failure(
		.Journal,
		"Program run %s already has a record with delivery index %d or call index %d",
		run_id,
		call.delivery_index,
		call.call_index,
	)
}

@(private)
memory_owned :: proc(s: ^Memory_Store, run_id: string, epoch: i64) -> (run: ^Memory_Run, err: Error) {
	found, claimed := s.runs[run_id]
	if !claimed {
		return nil, never_claimed(run_id)
	}
	if found.result_json != nil {
		return nil, fenced_out(run_id, epoch, "the run has finished")
	}
	if found.epoch != epoch {
		return nil, fenced_out(run_id, epoch, "the run is at epoch %d", found.epoch)
	}
	return found, nil
}

memory_journal_store :: proc(s: ^Memory_Store) -> Journal_Store {
	return {
		data = s,
		claim = proc(data: rawptr, header: Journal_Header, epoch: Maybe(i64), allocator: mem.Allocator) -> (j: Journal, err: Error) {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			run, claimed := s.runs[header.run_id]
			current := run.epoch if claimed else 0
			next := epoch.? or_else current + 1
			if next <= current {
				return {}, fenced_out(header.run_id, next, "the run is already at epoch %d", current)
			}
			if !claimed {
				run = new(Memory_Run, s.allocator)
				run.header = clone_header(header, s.allocator)
				run.calls.allocator = s.allocator
				run.indexes.allocator = s.allocator
				s.runs[run.header.run_id] = run
			}
			run.epoch = next
			return clone_journal(memory_run_journal(run), allocator), nil
		},
		record_call = proc(data: rawptr, run_id: string, epoch: i64, call: Recorded_Call) -> Error {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			run := memory_owned(s, run_id, epoch) or_return
			// Delivery indexes come in order, so one that isn't past the latest is a repeat.
			latest := run.calls[len(run.calls) - 1].delivery_index if len(run.calls) > 0 else -1
			if call.delivery_index <= latest || call.call_index in run.indexes {
				return repeated_index(run_id, call)
			}
			append(&run.calls, clone_call(call, s.allocator))
			run.indexes[call.call_index] = {}
			return nil
		},
		complete = proc(data: rawptr, run_id: string, epoch: i64, result_json: string) -> Error {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			run := memory_owned(s, run_id, epoch) or_return
			run.result_json = strings.clone(result_json, s.allocator)
			return nil
		},
		read = proc(data: rawptr, run_id: string, allocator: mem.Allocator) -> (Maybe(Journal), Error) {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			if run, claimed := s.runs[run_id]; claimed {
				return clone_journal(memory_run_journal(run), allocator), nil
			}
			return nil, nil
		},
		list_run_ids = proc(data: rawptr, prefix: string, allocator: mem.Allocator) -> ([]string, Error) {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			ids := make([dynamic]string, allocator)
			for run_id in s.runs {
				if strings.has_prefix(run_id, prefix) {
					append(&ids, strings.clone(run_id, allocator))
				}
			}
			return ids[:], nil
		},
		delete = proc(data: rawptr, run_id: string) -> (bool, Error) {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			run, claimed := s.runs[run_id]
			if !claimed {
				return false, nil
			}
			if run.result_json == nil {
				return false, not_finished(run_id)
			}
			memory_remove(s, run_id)
			return true, nil
		},
		delete_finished_before = proc(data: rawptr, prefix: string, started_before_ms: i64, allocator: mem.Allocator) -> ([]string, Error) {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			ids := make([dynamic]string, allocator)
			for run_id, run in s.runs {
				if strings.has_prefix(run_id, prefix) &&
				   run.result_json != nil &&
				   run.header.started_at_ms < started_before_ms {
					append(&ids, strings.clone(run_id, allocator))
				}
			}
			for run_id in ids {
				memory_remove(s, run_id)
			}
			return ids[:], nil
		},
	}
}

memory_snapshot_store :: proc(s: ^Memory_Store) -> Snapshot_Store {
	return {
		data = s,
		put = proc(data: rawptr, snapshot: Stored_Snapshot) -> Error {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			for &kept in s.snapshots {
				if kept.run_id == snapshot.run_id && kept.build == snapshot.build {
					if kept.delivered < snapshot.delivered {
						delete_snapshot(kept, s.allocator)
						kept = clone_snapshot(snapshot, s.allocator)
					}
					return nil
				}
			}
			append(&s.snapshots, clone_snapshot(snapshot, s.allocator))
			return nil
		},
		latest = proc(data: rawptr, run_id, build: string, allocator: mem.Allocator) -> (Maybe(Stored_Snapshot), Error) {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			for kept in s.snapshots {
				if kept.run_id == run_id && kept.build == build {
					return clone_snapshot(kept, allocator), nil
				}
			}
			return nil, nil
		},
		delete = proc(data: rawptr, run_id: string) -> Error {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			for i := len(s.snapshots) - 1; i >= 0; i -= 1 {
				if s.snapshots[i].run_id == run_id {
					delete_snapshot(s.snapshots[i], s.allocator)
					unordered_remove(&s.snapshots, i)
				}
			}
			return nil
		},
	}
}
