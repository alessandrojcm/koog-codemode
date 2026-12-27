package redis

import "core:encoding/json"
import "core:fmt"
import "core:mem"
import "core:strings"

import "../../../codemode"

// Each run has a hash `<prefix>{<run id>}:run` with its header, epoch and output, a list `:records` of its calls as JSON,
// a hash `:index` that makes both their indexes unique, and a hash `:snapshots`. The braces keep a run's keys in one hash
// slot, so the run id's own are escaped.
@(private)
key :: proc(c: ^Connection, run_id, name: string) -> string {
	return fmt.tprintf("%s{{%s}}:%s", prefix_of(c), tag(run_id), name)
}

@(private)
prefix_of :: proc(c: ^Connection) -> string {
	return c.prefix if c.prefix != "" else "codemode:"
}

@(private)
replaced :: proc(text: string, pairs: [][2]string) -> string {
	text := text
	for pair in pairs {
		text, _ = strings.replace_all(text, pair[0], pair[1], context.temp_allocator)
	}
	return text
}

@(private)
tag :: proc(run_id: string) -> string {
	return replaced(run_id, {{"%", "%25"}, {"{", "%7B"}, {"}", "%7D"}})
}

@(private)
untag :: proc(text: string) -> string {
	return replaced(text, {{"%7D", "}"}, {"%7B", "{"}, {"%25", "%"}})
}

// `text` as a `SCAN` pattern that matches only itself.
@(private)
glob :: proc(text: string) -> string {
	return replaced(text, {{`\`, `\\`}, {"*", `\*`}, {"?", `\?`}, {"[", `\[`}, {"]", `\]`}, {"^", `\^`}})
}

journal_store :: proc(c: ^Connection) -> codemode.Journal_Store {
	assert(strings.index_any(c.prefix, "{}") < 0, "a key prefix can't have braces")
	return {
		data = c,
		claim = claim,
		record_call = record_call,
		complete = complete,
		read = read,
		list_run_ids = list_run_ids,
		delete = delete_run,
		delete_finished_before = delete_finished_before,
	}
}

@(private)
claim :: proc(
	data: rawptr,
	header: codemode.Journal_Header,
	epoch: Maybe(i64),
	allocator: mem.Allocator,
) -> (
	journal: codemode.Journal,
	err: codemode.Error,
) {
	c := (^Connection)(data)
	explicit, is_explicit := epoch.?
	reply := run(
		c,
		.Claim,
		{key(c, header.run_id, "run"), key(c, header.run_id, "records")},
		{
			header.program_hash,
			fmt.tprint(header.random_seed),
			fmt.tprint(header.started_at_ms),
			fmt.tprint(explicit) if is_explicit else "",
			header.code_mode_tool,
		},
		durable = true,
	) or_return
	if item(reply, 0) == "ok" {
		return journal_of(reply, header.run_id, allocator)
	}
	return {}, codemode.fenced_out(header.run_id, explicit, "the run is already at epoch %s", item(reply, 1))
}

@(private)
read :: proc(
	data: rawptr,
	run_id: string,
	allocator: mem.Allocator,
) -> (
	journal: Maybe(codemode.Journal),
	err: codemode.Error,
) {
	c := (^Connection)(data)
	reply := run(c, .Read, {key(c, run_id, "run"), key(c, run_id, "records")}, {}) or_return
	if item(reply, 0) != "ok" {
		return nil, nil
	}
	return journal_of(reply, run_id, allocator)
}

// A call as its list has it. The arguments and the result are strings, to read back exactly as written.
@(private)
Record :: struct {
	seq, callId: i64,
	tool, args:  string,
	success:     Maybe(string),
	failure:     Maybe(string),
}

@(private)
journal_of :: proc(
	reply: Reply,
	run_id: string,
	allocator: mem.Allocator,
) -> (
	journal: codemode.Journal,
	err: codemode.Error,
) {
	FIRST_RECORD :: 8
	items := reply.([]Reply)
	calls := make([]codemode.Recorded_Call, len(items) - FIRST_RECORD, allocator)
	for &call, i in calls {
		record: Record
		if json.unmarshal_string(item(reply, FIRST_RECORD + i), &record, allocator = context.temp_allocator) != nil {
			return {}, codemode.failure(.Journal, "Program run %s's journal has a record that can't be read", run_id)
		}
		text, failed := record.failure.?
		if !failed {
			text = record.success.? or_else ""
		}
		call = {
			call_index     = record.callId,
			delivery_index = record.seq,
			tool           = clone(record.tool, allocator),
			args_json      = clone(record.args, allocator),
			answer         = {clone(text, allocator), failed},
		}
	}
	journal = {
		header = {
			run_id = clone(run_id, allocator),
			program_hash = clone(item(reply, 1), allocator),
			random_seed = number(item(reply, 2)),
			started_at_ms = number(item(reply, 3)),
			code_mode_tool = clone(item(reply, 7), allocator),
		},
		epoch = number(item(reply, 4)),
		calls = calls,
	}
	if item(reply, 5) == "1" {
		journal.result_json = clone(item(reply, 6), allocator)
	}
	return journal, nil
}

// Why a script wrote nothing.
@(private)
not_written :: proc(reply: Reply, run_id: string, epoch: i64) -> codemode.Error {
	switch item(reply, 0) {
	case "ok":
		return nil
	case "missing":
		return codemode.never_claimed(run_id)
	case "finished":
		return codemode.fenced_out(run_id, epoch, "the run has finished")
	}
	return codemode.fenced_out(run_id, epoch, "the run is at epoch %s", item(reply, 1))
}

@(private)
record_call :: proc(data: rawptr, run_id: string, epoch: i64, call: codemode.Recorded_Call) -> codemode.Error {
	c := (^Connection)(data)
	record := fmt.tprintf(
		`{{"seq":%d,"callId":%d,"tool":%s,"args":%s,"%s":%s}}`,
		call.delivery_index,
		call.call_index,
		codemode.quote(call.tool),
		codemode.quote(call.args_json),
		"failure" if call.answer.failed else "success",
		codemode.quote(call.answer.text),
	)
	reply := run(
		c,
		.Record_Call,
		{key(c, run_id, "run"), key(c, run_id, "records"), key(c, run_id, "index")},
		{fmt.tprint(epoch), fmt.tprint(call.delivery_index), fmt.tprint(call.call_index), record},
		durable = true,
	) or_return
	if strings.has_prefix(item(reply, 0), "duplicate") {
		return codemode.repeated_index(run_id, call)
	}
	return not_written(reply, run_id, epoch)
}

@(private)
complete :: proc(data: rawptr, run_id: string, epoch: i64, result_json: string) -> codemode.Error {
	c := (^Connection)(data)
	reply := run(c, .Complete, {key(c, run_id, "run")}, {fmt.tprint(epoch), result_json}, durable = true) or_return
	return not_written(reply, run_id, epoch)
}

// Walks every key of the database: for operators, not for a hot path.
@(private)
list_run_ids :: proc(
	data: rawptr,
	prefix: string,
	allocator: mem.Allocator,
) -> (
	run_ids: []string,
	err: codemode.Error,
) {
	c := (^Connection)(data)
	pattern := fmt.tprintf("%s{{%s*}}:run", glob(prefix_of(c)), glob(tag(prefix)))
	// `SCAN` may give a key more than once.
	found := make(map[string]struct{}, context.temp_allocator)
	cursor := "0"
	for {
		reply := command(c, "SCAN", cursor, "MATCH", pattern, "COUNT", "1000") or_return
		cursor = item(reply, 0)
		for scanned in reply.([]Reply)[1].([]Reply) {
			text := scanned.(string)
			found[untag(text[len(prefix_of(c)) + 1:len(text) - len("}:run")])] = {}
		}
		if cursor == "0" {
			break
		}
	}
	list := make([dynamic]string, allocator)
	for run_id in found {
		append(&list, clone(run_id, allocator))
	}
	return list[:], nil
}

@(private)
delete_one :: proc(c: ^Connection, run_id, started_before: string) -> (status: string, err: codemode.Error) {
	keys := []string{key(c, run_id, "run"), key(c, run_id, "records"), key(c, run_id, "index")}
	reply := run(c, .Delete, keys, {started_before}, durable = true) or_return
	return item(reply, 0), nil
}

@(private)
delete_run :: proc(data: rawptr, run_id: string) -> (deleted: bool, err: codemode.Error) {
	status := delete_one((^Connection)(data), run_id, "") or_return
	return status == "ok", codemode.not_finished(run_id) if status == "running" else nil
}

@(private)
delete_finished_before :: proc(
	data: rawptr,
	prefix: string,
	started_before_ms: i64,
	allocator: mem.Allocator,
) -> (
	run_ids: []string,
	err: codemode.Error,
) {
	c := (^Connection)(data)
	deleted := make([dynamic]string, allocator)
	for run_id in list_run_ids(c, prefix, context.temp_allocator) or_return {
		status := delete_one(c, run_id, fmt.tprint(started_before_ms)) or_return
		if status == "ok" {
			append(&deleted, clone(run_id, allocator))
		}
	}
	return deleted[:], nil
}

// Snapshots only save time, so they wait for no disk or replica.
snapshot_store :: proc(c: ^Connection) -> codemode.Snapshot_Store {
	assert(strings.index_any(c.prefix, "{}") < 0, "a key prefix can't have braces")
	return {
		data = c,
		put = proc(data: rawptr, s: codemode.Stored_Snapshot) -> codemode.Error {
			c := (^Connection)(data)
			args := []string{s.build, fmt.tprint(s.delivered), string(s.bytes)}
			_, err := run(c, .Snapshot_Put, {key(c, s.run_id, "snapshots")}, args)
			return err
		},
		latest = proc(
			data: rawptr,
			run_id, build: string,
			allocator: mem.Allocator,
		) -> (
			snapshot: Maybe(codemode.Stored_Snapshot),
			err: codemode.Error,
		) {
			c := (^Connection)(data)
			delivered, bytes := fmt.tprintf("delivered:%s", build), fmt.tprintf("bytes:%s", build)
			reply := command(c, "HMGET", key(c, run_id, "snapshots"), delivered, bytes) or_return
			if item(reply, 0) == "" {
				return nil, nil
			}
			return codemode.Stored_Snapshot {
					clone(run_id, allocator),
					clone(build, allocator),
					{u64(number(item(reply, 0))), transmute([]byte)clone(item(reply, 1), allocator)},
				},
				nil
		},
		delete = proc(data: rawptr, run_id: string) -> codemode.Error {
			c := (^Connection)(data)
			_, err := command(c, "DEL", key(c, run_id, "snapshots"))
			return err
		},
	}
}
