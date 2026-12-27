package postgres

import "core:encoding/hex"
import "core:encoding/json"
import "core:mem"
import "core:strings"

import "../codemode"

// A run's epoch is in its `runs` row, and every write locks that row: a write that waits behind another machine's claim
// sees the new epoch and writes nothing. A write is as durable as the server's `synchronous_commit` makes a commit; don't
// turn that off. If the connection fails after a commit, the write is reported as failed though it happened; the run
// then stops, and its recovery finds the call in the journal.
journal_store :: proc(db: ^Database) -> codemode.Journal_Store {
	return {
		data = db,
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
	db := (^Database)(data)
	conn := begin(db) or_return
	journal, err = claim_in(db, conn, header, epoch, allocator)
	return journal, end(db, conn, err)
}

@(private)
claim_in :: proc(
	db: ^Database,
	conn: ^PGconn,
	header: codemode.Journal_Header,
	epoch: Maybe(i64),
	allocator: mem.Allocator,
) -> (
	journal: codemode.Journal,
	err: codemode.Error,
) {
	first, explicit := epoch.?
	claimed := 0
	if !explicit || first >= 1 {
		on_conflict :=
			"SET epoch = EXCLUDED.epoch WHERE r.epoch < EXCLUDED.epoch" if explicit else "SET epoch = r.epoch + 1"
		sql := strings.concatenate(
			{
				`INSERT INTO {runs} AS r (run_id, program_hash, seed, start_epoch_ms, code_mode_tool, epoch)
				VALUES ($1, $2, $3, $4, $5, $6) ON CONFLICT (run_id) DO UPDATE `,
				on_conflict,
			},
			context.temp_allocator,
		)
		tool: Value = header.code_mode_tool
		if header.code_mode_tool == "" {
			tool = nil
		}
		params := []Value {
			header.run_id,
			header.program_hash,
			header.random_seed,
			header.started_at_ms,
			tool,
			first if explicit else 1,
		}
		_, claimed, _ = exec(conn, with_tables(db, sql), params) or_return
	}
	if claimed == 1 {
		found := read_in(db, conn, header.run_id, allocator) or_return
		return found.? or_else {}, nil
	}
	current, _, _ := state(db, conn, header.run_id) or_return
	return {}, codemode.fenced_out(header.run_id, first, "the run is already at epoch %d", current)
}

@(private)
state :: proc(
	db: ^Database,
	conn: ^PGconn,
	run_id: string,
) -> (
	epoch: i64,
	finished, exists: bool,
	err: codemode.Error,
) {
	sql := with_tables(db, "SELECT epoch, output IS NOT NULL FROM {runs} WHERE run_id = $1")
	rows, _, _ := exec(conn, sql, {run_id}) or_return
	if len(rows) == 0 {
		return
	}
	return number(rows[0][0]), text(rows[0][1]) == "t", true, nil
}

// Why a conditional write matched no row.
@(private)
not_written :: proc(db: ^Database, conn: ^PGconn, run_id: string, epoch: i64) -> codemode.Error {
	current, finished, exists := state(db, conn, run_id) or_return
	switch {
	case !exists:
		return codemode.never_claimed(run_id)
	case finished:
		return codemode.fenced_out(run_id, epoch, "the run has finished")
	}
	return codemode.fenced_out(run_id, epoch, "the run is at epoch %d", current)
}

@(private)
record_call :: proc(data: rawptr, run_id: string, epoch: i64, call: codemode.Recorded_Call) -> codemode.Error {
	db := (^Database)(data)
	conn := acquire(db) or_return
	defer release(db, conn)
	sql := with_tables(
		db,
		`WITH owner AS (
		  SELECT run_id FROM {runs} WHERE run_id = $1 AND epoch = $2 AND output IS NULL FOR UPDATE
		)
		INSERT INTO {records} (run_id, seq, call_id, tool, args_json, outcome, result)
		SELECT run_id, $3, $4, $5, $6, $7, $8 FROM owner`,
	)
	params := []Value {
		run_id,
		epoch,
		call.delivery_index,
		call.call_index,
		call.tool,
		call.args_json,
		"failure" if call.answer.failed else "success",
		// TEXT can't hold NUL, which a message may: as a JSON string it is escaped.
		quoted(call.answer.text) if call.answer.failed else call.answer.text,
	}
	_, written, repeated, err := exec(conn, sql, params)
	if repeated {
		return codemode.repeated_index(run_id, call)
	}
	if err == nil && written != 1 {
		return not_written(db, conn, run_id, epoch)
	}
	return err
}

@(private)
complete :: proc(data: rawptr, run_id: string, epoch: i64, result_json: string) -> codemode.Error {
	db := (^Database)(data)
	conn := acquire(db) or_return
	defer release(db, conn)
	sql := with_tables(db, "UPDATE {runs} SET output = $1 WHERE run_id = $2 AND epoch = $3 AND output IS NULL")
	_, written, _ := exec(conn, sql, {quoted(result_json), run_id, epoch}) or_return
	return nil if written == 1 else not_written(db, conn, run_id, epoch)
}

@(private)
quoted :: proc(value: string) -> string {
	return codemode.quote(value)
}

@(private)
unquoted :: proc(value: string, allocator: mem.Allocator) -> string {
	parsed, _ := json.parse_string(value, allocator = context.temp_allocator)
	decoded, _ := parsed.(json.String)
	return strings.clone(decoded, allocator)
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
	db := (^Database)(data)
	conn := acquire(db) or_return
	defer release(db, conn)
	return read_in(db, conn, run_id, allocator)
}

// In one statement, so that it is one consistent state.
@(private)
read_in :: proc(
	db: ^Database,
	conn: ^PGconn,
	run_id: string,
	allocator: mem.Allocator,
) -> (
	journal: Maybe(codemode.Journal),
	err: codemode.Error,
) {
	sql := with_tables(
		db,
		`SELECT r.program_hash, r.seed, r.start_epoch_ms, r.code_mode_tool, r.epoch, r.output,
		        c.seq, c.call_id, c.tool, c.args_json, c.outcome, c.result
		FROM {runs} r LEFT JOIN {records} c ON c.run_id = r.run_id
		WHERE r.run_id = $1 ORDER BY c.seq`,
	)
	rows, _, _ := exec(conn, sql, {run_id}) or_return
	if len(rows) == 0 {
		return nil, nil
	}
	first := rows[0]
	found := codemode.Journal {
		header = {
			run_id = strings.clone(run_id, allocator),
			program_hash = strings.clone(text(first[0]), allocator),
			random_seed = number(first[1]),
			started_at_ms = number(first[2]),
			code_mode_tool = strings.clone(text(first[3]), allocator),
		},
		epoch = number(first[4]),
	}
	if output, finished := first[5].?; finished {
		found.result_json = unquoted(output, allocator)
	}
	calls := make([dynamic]codemode.Recorded_Call, allocator)
	for row in rows {
		if row[6] == nil {
			continue
		}
		failed := text(row[10]) == "failure"
		answer := unquoted(text(row[11]), allocator) if failed else strings.clone(text(row[11]), allocator)
		append(
			&calls,
			codemode.Recorded_Call {
				delivery_index = number(row[6]),
				call_index = number(row[7]),
				tool = strings.clone(text(row[8]), allocator),
				args_json = strings.clone(text(row[9]), allocator),
				answer = {answer, failed},
			},
		)
	}
	found.calls = calls[:]
	return found, nil
}

@(private)
list_run_ids :: proc(data: rawptr, prefix: string, allocator: mem.Allocator) -> ([]string, codemode.Error) {
	db := (^Database)(data)
	return ids(db, "SELECT run_id FROM {runs} WHERE starts_with(run_id, $1)", {prefix}, allocator)
}

@(private)
ids :: proc(
	db: ^Database,
	sql: string,
	params: []Value,
	allocator: mem.Allocator,
) -> (
	run_ids: []string,
	err: codemode.Error,
) {
	rows, _ := query(db, with_tables(db, sql), ..params) or_return
	run_ids = make([]string, len(rows), allocator)
	for row, i in rows {
		run_ids[i] = strings.clone(text(row[0]), allocator)
	}
	return run_ids, nil
}

@(private)
delete_run :: proc(data: rawptr, run_id: string) -> (deleted: bool, err: codemode.Error) {
	db := (^Database)(data)
	conn := begin(db) or_return
	deleted, err = delete_in(db, conn, run_id)
	return deleted, end(db, conn, err)
}

@(private)
delete_in :: proc(db: ^Database, conn: ^PGconn, run_id: string) -> (deleted: bool, err: codemode.Error) {
	sql := with_tables(db, "DELETE FROM {runs} WHERE run_id = $1 AND output IS NOT NULL")
	_, count, _ := exec(conn, sql, {run_id}) or_return
	if count == 1 {
		return true, nil
	}
	_, _, exists := state(db, conn, run_id) or_return
	return false, codemode.not_finished(run_id) if exists else nil
}

@(private)
delete_finished_before :: proc(
	data: rawptr,
	prefix: string,
	started_before_ms: i64,
	allocator: mem.Allocator,
) -> (
	[]string,
	codemode.Error,
) {
	sql :: `DELETE FROM {runs} WHERE starts_with(run_id, $1) AND output IS NOT NULL AND start_epoch_ms < $2
	RETURNING run_id`
	return ids((^Database)(data), sql, {prefix, started_before_ms}, allocator)
}

snapshot_store :: proc(db: ^Database) -> codemode.Snapshot_Store {
	return {data = db, put = proc(data: rawptr, s: codemode.Stored_Snapshot) -> codemode.Error {
				db := (^Database)(data)
				sql := with_tables(
					db,
					`INSERT INTO {snapshots} AS s (run_id, build, delivered, bytes) VALUES ($1, $2, $3, $4)
			ON CONFLICT (run_id, build) DO UPDATE SET delivered = EXCLUDED.delivered, bytes = EXCLUDED.bytes
			WHERE s.delivered < EXCLUDED.delivered`,
				)
				_, _, err := query(db, sql, s.run_id, s.build, i64(s.delivered), s.bytes)
				return err
			}, latest = proc(
				data: rawptr,
				run_id, build: string,
				allocator: mem.Allocator,
			) -> (
				found: Maybe(codemode.Stored_Snapshot),
				err: codemode.Error,
			) {
				db := (^Database)(data)
				sql := with_tables(
					db,
					"SELECT delivered, encode(bytes, 'hex') FROM {snapshots} WHERE run_id = $1 AND build = $2",
				)
				rows, _ := query(db, sql, run_id, build) or_return
				if len(rows) == 0 {
					return nil, nil
				}
				bytes, _ := hex.decode(transmute([]byte)text(rows[0][1]), allocator)
				return codemode.Stored_Snapshot {
						strings.clone(run_id, allocator),
						strings.clone(build, allocator),
						{u64(number(rows[0][0])), bytes},
					},
					nil
			}, delete = proc(data: rawptr, run_id: string) -> codemode.Error {
				db := (^Database)(data)
				_, _, err := query(db, with_tables(db, "DELETE FROM {snapshots} WHERE run_id = $1"), run_id)
				return err
			}}
}

checkpoint_store :: proc(db: ^Database) -> codemode.Checkpoint_Store {
	return {data = db, claim = proc(
				data: rawptr,
				session_id: string,
				epoch: i64,
				allocator: mem.Allocator,
			) -> (
				messages_json: Maybe(string),
				err: codemode.Error,
			) {
				db := (^Database)(data)
				sql := with_tables(
					db,
					`INSERT INTO {checkpoints} AS c (session_id, epoch) VALUES ($1, $2)
			ON CONFLICT (session_id) DO UPDATE SET epoch = EXCLUDED.epoch WHERE c.epoch <= EXCLUDED.epoch
			RETURNING messages`,
				)
				rows, _ := query(db, sql, session_id, epoch) or_return
				if len(rows) == 0 {
					return nil, codemode.checkpoint_fenced_out(session_id, epoch)
				}
				if messages, saved := rows[0][0].?; saved {
					return strings.clone(messages, allocator), nil
				}
				return nil, nil
			}, save = proc(data: rawptr, session_id: string, epoch: i64, messages_json: string) -> codemode.Error {
				db := (^Database)(data)
				sql := with_tables(db, "UPDATE {checkpoints} SET messages = $3 WHERE session_id = $1 AND epoch = $2")
				_, written := query(db, sql, session_id, epoch, messages_json) or_return
				return nil if written == 1 else codemode.checkpoint_fenced_out(session_id, epoch)
			}, delete = proc(data: rawptr, session_id: string) -> codemode.Error {
				db := (^Database)(data)
				_, _, err := query(db, with_tables(db, "DELETE FROM {checkpoints} WHERE session_id = $1"), session_id)
				return err
			}}
}
