package codemode

import "core:mem"
import "core:slice"
import "core:strings"
import "core:time"

// What an operator does with durable runs once a supervisor has given up on a session, and what keeps the journal from
// growing forever. Abandon or delete a run only once its supervisor has stopped running the session: an owner still
// running a deleted run could write to a new one under the same id.

// The id of the run of code-mode call `call_id` in session `session_id`.
make_run_id :: proc(session_id, call_id: string, allocator := context.allocator) -> string {
	prefix := run_id_prefix(session_id, context.temp_allocator)
	return strings.concatenate({prefix, call_id}, allocator)
}

// What the ids of a session's runs, and of no other's, start with: the session id with `\` and `:` escaped.
run_id_prefix :: proc(session_id: string, allocator := context.allocator) -> string {
	b := strings.builder_make(allocator)
	for i in 0 ..< len(session_id) {
		if session_id[i] == '\\' || session_id[i] == ':' {
			strings.write_byte(&b, '\\')
		}
		strings.write_byte(&b, session_id[i])
	}
	strings.write_byte(&b, ':')
	return strings.to_string(b)
}

// The session's journals, by run id. `journal_result` reads how one ended, `destroy_journals` frees them.
list_runs :: proc(durable: Durable, session_id: string, allocator := context.allocator) -> (journals: []Journal, err: Error) {
	store := durable.journal
	prefix := run_id_prefix(session_id, context.temp_allocator)
	ids := store.list_run_ids(store.data, prefix, context.temp_allocator) or_return
	slice.sort(ids)
	found := make([dynamic]Journal, allocator)
	for id in ids {
		journal, read_err := store.read(store.data, id, allocator)
		if read_err != nil {
			destroy_journals(found[:], allocator)
			return nil, read_err
		}
		if j, ok := journal.?; ok {
			append(&found, j)
		}
	}
	return found[:], nil
}

destroy_journals :: proc(journals: []Journal, allocator := context.allocator) {
	for j in journals {
		destroy_journal(j, allocator)
	}
	delete(journals, allocator)
}

// How the run ended. False if it hasn't.
journal_result :: proc(journal: Journal, allocator := context.allocator) -> (result: Result, ok: bool) {
	return result_from_json(journal.result_json.? or_return, allocator)
}

abandoned :: proc(journal: Journal) -> bool {
	result := journal_result(journal, context.temp_allocator) or_else Success{}
	failed, _ := result.(Program_Failure)
	return failed.kind == ABANDONED
}

ABANDON_REASON ::
	"The program run could not be recovered and was abandoned before it finished. Write a new program for what is left " +
	"to do."

@(private)
ABANDON_TRIES :: 3

// Ends an unfinished run: fences out any owner, and records a failure of kind `Abandoned` with `reason` and the calls the
// journal holds. The session's next attempt gets that failure instead of replaying the program, and its LLM can write a
// new one for what is left. False if the run had finished; an error if it was never claimed. It doesn't help with
// `.Program_Mismatch`: delete that run, or use a new session.
abandon :: proc(durable: Durable, run_id: string, reason := ABANDON_REASON) -> (did: bool, err: Error) {
	store := durable.journal
	for _ in 0 ..< ABANDON_TRIES {
		read := store.read(store.data, run_id, context.temp_allocator) or_return
		current, claimed := read.?
		if !claimed {
			return false, never_claimed(run_id)
		}
		if current.result_json != nil {
			return false, nil
		}
		owned := store.claim(store.data, current.header, nil, context.temp_allocator) or_return
		// Finished meanwhile; or deleted and started again by someone else, and not the run to abandon.
		if owned.result_json != nil || owned.header != current.header {
			return false, nil
		}
		result := Program_Failure {
			kind    = ABANDONED,
			message = reason,
			calls   = completed_calls(owned.calls, context.temp_allocator),
		}
		err = store.complete(store.data, run_id, owned.epoch, result_to_json(result, context.temp_allocator))
		if kind, failed := kind_of(err); failed {
			if kind == .Fenced_Out {
				continue
			}
			return false, err
		}
		if owned.epoch <= current.epoch {
			// Epochs only rise while a journal lives, so this claim created the journal: the run finished and was deleted
			// since it was read. Leave none behind.
			store.delete(store.data, run_id) or_return
			return false, nil
		}
		return true, delete_snapshots(durable, {run_id})
	}
	return false, failure(
		.Journal,
		"Program run %s was claimed by someone else each time it was abandoned; stop its supervisor first",
		run_id,
	)
}

// Deletes a finished run's journal and snapshots. False if it has no journal. Running the session again then runs the
// program from the start, with new call keys.
delete_run :: proc(durable: Durable, run_id: string) -> (deleted: bool, err: Error) {
	store := durable.journal
	deleted = store.delete(store.data, run_id) or_return
	return deleted, delete_snapshots(durable, {run_id})
}

// Deletes every finished run that started before `started_before`, of one session if `session_id` is given. Returns the
// ids of the runs it deleted, which `destroy_run_ids` frees.
delete_finished_before :: proc(
	durable: Durable,
	started_before: time.Time,
	session_id := "",
	allocator := context.allocator,
) -> (
	run_ids: []string,
	err: Error,
) {
	store := durable.journal
	prefix := run_id_prefix(session_id, context.temp_allocator) if session_id != "" else ""
	ms := time.time_to_unix_nano(started_before) / 1_000_000
	run_ids = store.delete_finished_before(store.data, prefix, ms, allocator) or_return
	return run_ids, delete_snapshots(durable, run_ids)
}

destroy_run_ids :: proc(run_ids: []string, allocator := context.allocator) {
	delete_strings(run_ids, allocator)
}

@(private)
delete_snapshots :: proc(durable: Durable, run_ids: []string) -> Error {
	if store, ok := durable.snapshots.?; ok {
		for run_id in run_ids {
			store.delete(store.data, run_id) or_return
		}
	}
	return nil
}

@(private)
clone_result :: proc(result: Result, allocator: mem.Allocator) -> Result {
	switch r in result {
	case Success:
		return Success{strings.clone(r.value_json, allocator), clone_strings(r.logs, allocator)}
	case Program_Failure:
		calls := make([]Completed_Call, len(r.calls), allocator)
		for call, i in r.calls {
			calls[i] = {
				strings.clone(call.tool, allocator),
				strings.clone(call.args_json, allocator),
				{strings.clone(call.answer.text, allocator), call.answer.failed},
			}
		}
		return Program_Failure {
			kind = strings.clone(r.kind, allocator),
			message = strings.clone(r.message, allocator),
			limit = strings.clone(r.limit, allocator),
			logs = clone_strings(r.logs, allocator),
			calls = calls,
		}
	}
	return {}
}
