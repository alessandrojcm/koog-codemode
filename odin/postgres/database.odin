/*
Durable code mode in PostgreSQL, shared by every machine that uses the same database: the stores of journals, snapshots
and checkpoints, and a supervisor whose sessions move between machines.

	db := postgres.Database{conninfo = "host=localhost dbname=app"}
	defer postgres.close(&db)
	postgres.create_tables(&db) or_return

	durable := codemode.Durable{journal = postgres.journal_store(&db), snapshots = postgres.snapshot_store(&db)}

It links libpq, which `codemode` itself doesn't need.
*/
package postgres

import "base:runtime"
import "core:c"
import "core:fmt"
import "core:mem"
import "core:strconv"
import "core:strings"
import "core:sync"

import "../codemode"

// A PostgreSQL database, with a pool of connections that any thread may use. Set the first fields; it must not be moved
// once in use. Free it with `close`.
Database :: struct {
	// libpq's connection string or URI, such as `postgresql://user:password@host/database`.
	conninfo:        string,
	// What the tables' names start with, optionally with a schema: `app.codemode_`. Empty is `codemode_`. The first three
	// are also the Kotlin and Elixir libraries' tables, so their operator functions read these runs too. A run can only be
	// continued by the language that started it, since each hashes its tools' types in its own way.
	prefix:          string,
	// Connections open at once; 0 is 10. Further threads wait for one.
	max_connections: int,

	mutex:           sync.Mutex,
	freed:           sync.Cond,
	allocator:       mem.Allocator,
	idle:            [dynamic]^PGconn,
	open:            int,
}

// Closes the connections, none of which may be in use.
close :: proc(db: ^Database) {
	sync.mutex_guard(&db.mutex)
	for conn in db.idle {
		PQfinish(conn)
	}
	delete(db.idle)
	db.idle = nil
	db.open = 0
	db.allocator = {}
}

// A statement's parameter; nil is NULL.
Value :: union {
	string,
	i64,
	[]byte,
}

// A result's rows. A nil value is NULL; every other is PostgreSQL's text for it.
Rows :: [][]Maybe(string)

// Runs one statement, for a tool's own tables, say. The rows are in `allocator`. `affected` counts the rows it wrote.
query :: proc(
	db: ^Database,
	sql: string,
	params: ..Value,
	allocator := context.temp_allocator,
) -> (
	rows: Rows,
	affected: int,
	err: codemode.Error,
) {
	conn := acquire(db) or_return
	defer release(db, conn)
	rows, affected, _, err = exec(conn, sql, params, allocator)
	return
}

@(private)
acquire :: proc(db: ^Database) -> (conn: ^PGconn, err: codemode.Error) {
	{
		sync.mutex_guard(&db.mutex)
		if db.allocator.procedure == nil {
			db.allocator = context.allocator
			db.idle.allocator = db.allocator
		}
		most := db.max_connections if db.max_connections > 0 else 10
		for len(db.idle) == 0 && db.open >= most {
			sync.cond_wait(&db.freed, &db.mutex)
		}
		if len(db.idle) > 0 {
			return pop(&db.idle), nil
		}
		db.open += 1
	}
	conn = PQconnectdb(strings.clone_to_cstring(db.conninfo, context.temp_allocator))
	if PQstatus(conn) != CONNECTION_OK {
		err = codemode.failure(.Store, "PostgreSQL can't be reached: %s", trimmed(PQerrorMessage(conn)))
		release(db, conn)
		return nil, err
	}
	// Notices, such as that a table exists already, would go to stderr.
	PQsetNoticeProcessor(conn, proc "c" (_: rawptr, _: cstring) {}, nil)
	return conn, nil
}

@(private)
release :: proc(db: ^Database, conn: ^PGconn) {
	sync.mutex_guard(&db.mutex)
	if PQstatus(conn) == CONNECTION_OK {
		append(&db.idle, conn)
	} else {
		PQfinish(conn)
		db.open -= 1
	}
	sync.cond_signal(&db.freed)
}

@(private)
trimmed :: proc(message: cstring) -> string {
	return strings.trim_space(string(message))
}

@(private)
exec :: proc(
	conn: ^PGconn,
	sql: string,
	params: []Value,
	allocator := context.temp_allocator,
) -> (
	rows: Rows,
	affected: int,
	repeated: bool,
	err: codemode.Error,
) {
	for param in params {
		if value, is_text := param.(string); is_text && strings.index_byte(value, 0) >= 0 {
			return nil, 0, false, codemode.failure(.Store, "PostgreSQL's text can't hold a NUL")
		}
	}
	result := send(conn, sql, params)
	defer PQclear(result)
	switch PQresultStatus(result) {
	case PGRES_COMMAND_OK, PGRES_TUPLES_OK:
	case:
		message := trimmed(PQresultErrorMessage(result))
		if message == "" {
			message = trimmed(PQerrorMessage(conn))
		}
		repeated = string(PQresultErrorField(result, SQLSTATE)) == UNIQUE_VIOLATION
		return nil, 0, repeated, codemode.failure(.Store, "PostgreSQL: %s", message)
	}
	affected, _ = strconv.parse_int(string(PQcmdTuples(result)), 10)
	rows = make(Rows, int(PQntuples(result)), allocator)
	for &row, r in rows {
		row = make([]Maybe(string), int(PQnfields(result)), allocator)
		for &value, f in row {
			if PQgetisnull(result, c.int(r), c.int(f)) == 0 {
				length := int(PQgetlength(result, c.int(r), c.int(f)))
				value = strings.clone(string(PQgetvalue(result, c.int(r), c.int(f))[:length]), allocator)
			}
		}
	}
	return rows, affected, false, nil
}

@(private)
send :: proc(conn: ^PGconn, sql: string, params: []Value) -> ^PGresult {
	runtime.DEFAULT_TEMP_ALLOCATOR_TEMP_GUARD()
	values := make([]rawptr, len(params), context.temp_allocator)
	lengths := make([]c.int, len(params), context.temp_allocator)
	formats := make([]c.int, len(params), context.temp_allocator)
	for param, i in params {
		switch value in param {
		case string:
			values[i] = rawptr(strings.clone_to_cstring(value, context.temp_allocator))
		case i64:
			values[i] = rawptr(fmt.ctprintf("%d", value))
		case []byte:
			// Not nil, which would be NULL.
			values[i] = raw_data(value) if len(value) > 0 else raw_data(lengths)
			lengths[i] = c.int(len(value))
			formats[i] = 1
		}
	}
	command := strings.clone_to_cstring(sql, context.temp_allocator)
	return PQexecParams(
		conn,
		command,
		c.int(len(params)),
		nil,
		raw_data(values),
		raw_data(lengths),
		raw_data(formats),
		0,
	)
}

@(private)
text :: proc(value: Maybe(string)) -> string {
	return value.? or_else ""
}

@(private)
number :: proc(value: Maybe(string)) -> i64 {
	parsed, _ := strconv.parse_i64(text(value), 10)
	return parsed
}

// The name of table `name`, in the temporary allocator.
@(private)
table :: proc(db: ^Database, name: string) -> string {
	return strings.concatenate({db.prefix if db.prefix != "" else DEFAULT_PREFIX, name}, context.temp_allocator)
}

// `sql` with each `{name}` made the name of that table. In the temporary allocator.
@(private)
with_tables :: proc(db: ^Database, sql: string) -> string {
	b := strings.builder_make(context.temp_allocator)
	rest := sql
	for {
		start := strings.index_byte(rest, '{')
		if start < 0 {
			break
		}
		end := start + strings.index_byte(rest[start:], '}')
		strings.write_string(&b, rest[:start])
		strings.write_string(&b, table(db, rest[start + 1:end]))
		rest = rest[end + 1:]
	}
	strings.write_string(&b, rest)
	return strings.to_string(b)
}

DEFAULT_PREFIX :: "codemode_"

// PostgreSQL's limit for an identifier.
@(private)
MAX_IDENTIFIER :: 63

// Whether `prefix` is `[schema.]prefix`, of plain identifiers, so that it can't inject SQL.
@(private)
is_prefix :: proc(prefix: string) -> bool {
	plain :: proc(name: string, longest: int) -> bool {
		for i in 0 ..< len(name) {
			switch name[i] {
			case 'a' ..= 'z', 'A' ..= 'Z', '_':
			case '0' ..= '9':
				if i == 0 {
					return false
				}
			case:
				return false
			}
		}
		return len(name) <= longest
	}
	name := prefix
	if dot := strings.index_byte(prefix, '.'); dot >= 0 {
		if dot == 0 || !plain(prefix[:dot], MAX_IDENTIFIER) {
			return false
		}
		name = prefix[dot + 1:]
	}
	return plain(name, MAX_IDENTIFIER - len("checkpoints"))
}

@(private, rodata)
DDL := [?]string {
	`CREATE TABLE IF NOT EXISTS {runs} (
	  run_id TEXT PRIMARY KEY,
	  program_hash TEXT NOT NULL,
	  seed BIGINT NOT NULL,
	  start_epoch_ms BIGINT NOT NULL,
	  epoch BIGINT NOT NULL,
	  output TEXT,
	  code_mode_tool TEXT
	)`,
	`ALTER TABLE {runs} ADD COLUMN IF NOT EXISTS code_mode_tool TEXT`,
	`CREATE TABLE IF NOT EXISTS {records} (
	  run_id TEXT NOT NULL REFERENCES {runs} (run_id) ON DELETE CASCADE,
	  seq BIGINT NOT NULL,
	  call_id BIGINT NOT NULL,
	  tool TEXT NOT NULL,
	  args_json TEXT NOT NULL,
	  outcome TEXT NOT NULL CHECK (outcome IN ('success', 'failure')),
	  result TEXT NOT NULL,
	  PRIMARY KEY (run_id, seq),
	  UNIQUE (run_id, call_id)
	)`,
	`CREATE TABLE IF NOT EXISTS {snapshots} (
	  run_id TEXT NOT NULL,
	  build TEXT NOT NULL,
	  delivered BIGINT NOT NULL,
	  bytes BYTEA NOT NULL,
	  PRIMARY KEY (run_id, build)
	)`,
	`CREATE TABLE IF NOT EXISTS {checkpoints} (
	  session_id TEXT PRIMARY KEY,
	  epoch BIGINT NOT NULL,
	  messages TEXT
	)`,
	`CREATE TABLE IF NOT EXISTS {sessions} (
	  session_id TEXT PRIMARY KEY,
	  agent TEXT NOT NULL,
	  input TEXT NOT NULL,
	  status TEXT NOT NULL DEFAULT 'running' CHECK (status IN ('running', 'completed', 'failed')),
	  attempt BIGINT NOT NULL DEFAULT 0,
	  node TEXT,
	  lease_until TIMESTAMPTZ,
	  output TEXT,
	  failure TEXT
	)`,
}

// The statements that create the tables, each idempotent, to run in your migrations. In the temporary allocator.
ddl :: proc(db: ^Database) -> (statements: []string, err: codemode.Error) {
	if !is_prefix(db.prefix) {
		return nil, codemode.failure(.Setup, "table prefix %q must be [schema.]prefix, of plain identifiers", db.prefix)
	}
	statements = make([]string, len(DDL), context.temp_allocator)
	for sql, i in DDL {
		statements[i] = with_tables(db, sql)
	}
	return statements, nil
}

// Creates the tables if they don't exist. Safe on every startup, and from several machines at once.
create_tables :: proc(db: ^Database) -> codemode.Error {
	statements := ddl(db) or_return
	conn := begin(db) or_return
	// The other libraries' lock, since they create the same tables.
	lock := fmt.tprintf("koog-codemode-schema:%s", table(db, ""))
	_, _, _, err := exec(conn, "SELECT pg_advisory_xact_lock(hashtext($1))", {lock})
	for sql in statements {
		if err == nil {
			_, _, _, err = exec(conn, sql, nil)
		}
	}
	return end(db, conn, err)
}

// A connection in a transaction, for `end`.
@(private)
begin :: proc(db: ^Database) -> (conn: ^PGconn, err: codemode.Error) {
	conn = acquire(db) or_return
	if _, _, _, err = exec(conn, "BEGIN", nil); err != nil {
		release(db, conn)
		return nil, err
	}
	return conn, nil
}

// Commits, or rolls back if there is an error, and returns that.
@(private)
end :: proc(db: ^Database, conn: ^PGconn, err: codemode.Error) -> codemode.Error {
	defer release(db, conn)
	if err != nil {
		_, _, _, _ = exec(conn, "ROLLBACK", nil)
		return err
	}
	_, _, _, failed := exec(conn, "COMMIT", nil)
	return failed
}
