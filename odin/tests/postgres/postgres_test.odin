package postgres_tests

import "core:fmt"
import "core:log"
import "core:strings"
import "core:sync"
import "core:testing"
import "core:thread"
import "core:time"

import "../../codemode"
import "../../contract"
import "../../postgres"
import "../../internal"

CONNINFO :: "host=127.0.0.1 port=55434 user=codemode password=codemode dbname=codemode"

// A database of docker-compose.yml's PostgreSQL, with tables of its own.
open :: proc(t: ^testing.T, db: ^postgres.Database, loc := #caller_location) {
	@(static) last: int
	db.conninfo = CONNINFO
	db.prefix = fmt.aprintf("t%d_%d_", time.time_to_unix_nano(time.now()), sync.atomic_add(&last, 1))
	testing.expect_value(t, postgres.create_tables(db), nil, loc)
}

close :: proc(db: ^postgres.Database) {
	for name in ([]string{"records", "runs", "snapshots", "checkpoints", "sessions"}) {
		_, _, err := postgres.query(db, fmt.tprintf("DROP TABLE %s%s", db.prefix, name))
		assert(err == nil)
	}
	postgres.close(db)
	delete(db.prefix)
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
	message := f.message
	testing.expectf(t, strings.contains(message, part), "%q should have %q", message, part, loc = loc)
}

@(test)
the_stores_keep_their_contracts :: proc(t: ^testing.T) {
	db: postgres.Database
	open(t, &db)
	defer close(&db)
	// As another machine has it.
	other := postgres.Database {
		conninfo = db.conninfo,
		prefix   = db.prefix,
	}
	defer postgres.close(&other)
	contract.journal_store_contract(t, postgres.journal_store(&db), postgres.journal_store(&other))
	contract.snapshot_store_contract(t, postgres.snapshot_store(&db))
	contract.checkpoint_store_contract(t, postgres.checkpoint_store(&db))
}

@(test)
the_cluster_keeps_its_contract :: proc(t: ^testing.T) {
	db: postgres.Database
	open(t, &db)
	defer close(&db)
	c := node(&db, {contract.probe_agent()})
	postgres.start(&c)
	defer postgres.stop(&c)
	contract.supervisor_contract(t, postgres.cluster_supervisor(&c))
}

@(test)
a_database_that_cannot_be_reached_is_an_error :: proc(t: ^testing.T) {
	db := postgres.Database {
		conninfo = "host=127.0.0.1 port=1 connect_timeout=2",
	}
	defer postgres.close(&db)
	store := postgres.journal_store(&db)
	_, err := store.read(store.data, "run-1", context.temp_allocator)
	expect_kind(t, .Store, err, "can't be reached")
	_, err = store.claim(store.data, {run_id = "run-1"}, nil, context.temp_allocator)
	expect_kind(t, .Store, err)
	expect_kind(t, .Store, store.record_call(store.data, "run-1", 1, {}))
}

// A connection the server closed is an error once, and then replaced.
@(test)
a_lost_connection_is_replaced :: proc(t: ^testing.T) {
	db: postgres.Database
	open(t, &db)
	defer close(&db)
	db.max_connections = 1
	_, _, err := postgres.query(&db, "SELECT pg_terminate_backend(pg_backend_pid())")
	expect_kind(t, .Store, err)
	rows, _, again := postgres.query(&db, "SELECT $1::bigint + 1, NULL", i64(1))
	testing.expect_value(t, again, nil)
	testing.expect_value(t, rows[0][0], "2")
	testing.expect_value(t, rows[0][1], nil)
	_, _, err = postgres.query(&db, "SELECT $1", "a\x00b")
	expect_kind(t, .Store, err, "NUL")
}

@(test)
creating_the_tables_is_idempotent_also_at_once :: proc(t: ^testing.T) {
	db: postgres.Database
	open(t, &db)
	defer close(&db)
	Creator :: struct {
		db:  ^postgres.Database,
		err: codemode.Error,
	}
	creators: [8]Creator
	threads: [8]^thread.Thread
	for &c, i in creators {
		c.db = &db
		threads[i] = internal.start_thread(
			&c,
			proc(c: ^Creator) {c.err = codemode.clone_error(postgres.create_tables(c.db))},
			context,
			context.allocator,
		)
	}
	for th, i in threads {
		thread.destroy(th)
		testing.expect_value(t, creators[i].err, nil)
	}
}

@(test)
a_prefix_that_is_no_plain_identifier_is_rejected :: proc(t: ^testing.T) {
	long := strings.repeat("a", 53, context.temp_allocator)
	for prefix in ([]string{"a b", "a;", "1a", "a.b.c", `"a"`, "a-", ".a", long, "a\n"}) {
		_, err := postgres.ddl(&{prefix = prefix})
		expect_kind(t, .Setup, err)
	}
	for prefix in ([]string{"", "app.", "app.codemode_", "Codemode_1"}) {
		statements, err := postgres.ddl(&{prefix = prefix})
		testing.expect_value(t, err, nil)
		testing.expect_value(t, len(statements), 6)
	}
}

// The other libraries' format: the result is JSON in a JSON string.
@(test)
a_stored_result_reads_back_in_sql :: proc(t: ^testing.T) {
	db: postgres.Database
	open(t, &db)
	defer close(&db)
	durable := codemode.Durable {
		journal = postgres.journal_store(&db),
	}
	result, err := codemode.run({}, "return 36", {durable = durable, session_id = "s", call_id = "c"})
	defer codemode.destroy_result(result)
	testing.expect_value(t, err, nil)
	rows, _, _ := postgres.query(&db, fmt.tprintf("SELECT output::json #>> '{{}}' FROM %sruns", db.prefix))
	testing.expect_value(t, rows[0][0], `{"type":"success","value":36}`)
}

// ---------- Cluster ----------

node :: proc(db: ^postgres.Database, agents: []codemode.Supervised_Agent) -> postgres.Cluster {
	return {db = db, agents = agents, poll = 20 * time.Millisecond, lease = 300 * time.Millisecond}
}

// An agent whose first attempt waits until it is told to stop.
Stuck :: struct {
	started: sync.Sema,
	go:      sync.Sema,
	stopped: int,
	ran:     int,
}

stuck :: proc(s: ^Stuck, input: string, attempt: codemode.Attempt) -> (string, codemode.Error) {
	sync.atomic_add(&s.ran, 1)
	sync.sema_post(&s.started)
	if attempt.number > 1 {
		return "taken", nil
	}
	for !codemode.stopping(attempt.stop) {
		time.sleep(time.Millisecond)
	}
	sync.atomic_add(&s.stopped, 1)
	return "", codemode.failure(.Died, "told to stop")
}

waits :: proc(s: ^Stuck, input: string, attempt: codemode.Attempt) -> (string, codemode.Error) {
	sync.atomic_add(&s.ran, 1)
	sync.sema_post(&s.started)
	sync.sema_wait(&s.go)
	return input, nil
}

Caller :: struct {
	cluster: ^postgres.Cluster,
	agent:   codemode.Supervised_Agent,
	id:      string,
	output:  string,
	err:     codemode.Error,
	thread:  ^thread.Thread,
}

call :: proc(caller: ^Caller) {
	caller.thread = internal.start_thread(
		caller,
		proc(c: ^Caller) {
			s := postgres.cluster_supervisor(c.cluster)
			err: codemode.Error
			c.output, err = codemode.supervise(s, c.agent, c.id, c.id, 20 * time.Second)
			c.err = codemode.clone_error(err)
		},
		context,
		context.allocator,
	)
}

finish :: proc(caller: ^Caller) {
	thread.destroy(caller.thread)
	caller.thread = nil
}

@(test)
a_node_that_stops_renewing_loses_its_session_and_its_attempt_is_stopped :: proc(t: ^testing.T) {
	context.logger = log.nil_logger()
	db: postgres.Database
	open(t, &db)
	defer close(&db)
	state: Stuck
	agent := codemode.supervised("stuck", &state, stuck)
	first := node(&db, {agent})
	postgres.start(&first)
	defer postgres.stop(&first)
	caller := Caller {
		cluster = &first,
		agent   = agent,
		id      = "s",
	}
	call(&caller)
	sync.sema_wait(&state.started)
	// It renews, so nobody else has it.
	time.sleep(600 * time.Millisecond)
	testing.expect_value(t, state.ran, 1)

	// Its worker hangs, as a machine that is cut off does.
	sync.mutex_lock(&first.mutex)
	second := node(&db, {agent})
	postgres.start(&second)
	defer postgres.stop(&second)
	finish(&caller)
	defer delete(caller.output)
	testing.expect_value(t, caller.err, nil)
	testing.expect_value(t, caller.output, `"taken"`)
	testing.expect_value(t, sync.atomic_load(&state.stopped), 0)
	sync.mutex_unlock(&first.mutex)
	for _ in 0 ..< 200 {
		if sync.atomic_load(&state.stopped) == 1 {
			break
		}
		time.sleep(10 * time.Millisecond)
	}
	testing.expect_value(t, state.stopped, 1)
	testing.expect_value(t, state.ran, 2)
}

@(test)
a_session_whose_node_dies_on_its_last_attempt_fails :: proc(t: ^testing.T) {
	context.logger = log.nil_logger()
	db: postgres.Database
	open(t, &db)
	defer close(&db)
	state: Stuck
	agent := codemode.supervised("stuck", &state, stuck)
	first := node(&db, {agent})
	first.max_attempts = 1
	postgres.start(&first)
	defer postgres.stop(&first)
	caller := Caller {
		cluster = &first,
		agent   = agent,
		id      = "s",
	}
	call(&caller)
	sync.sema_wait(&state.started)
	sync.mutex_lock(&first.mutex)
	second := node(&db, {agent})
	second.max_attempts = 1
	postgres.start(&second)
	defer postgres.stop(&second)
	finish(&caller)
	sync.mutex_unlock(&first.mutex)
	defer codemode.destroy_error(caller.err)
	expect_kind(t, .Session_Failed, caller.err, "failed after 1 attempts: its node died")
	testing.expect_value(t, state.ran, 1)
}

@(test)
a_stopped_node_gives_its_sessions_up_at_once :: proc(t: ^testing.T) {
	context.logger = log.nil_logger()
	db: postgres.Database
	open(t, &db)
	defer close(&db)
	state: Stuck
	agent := codemode.supervised("stuck", &state, stuck)
	first, second := node(&db, {agent}), node(&db, {agent})
	first.lease = time.Hour
	postgres.start(&first)
	caller := Caller {
		cluster = &second,
		agent   = agent,
		id      = "s",
	}
	insert := fmt.tprintf("INSERT INTO %ssessions (session_id, agent, input) VALUES ('s', 'stuck', '\"s\"')", db.prefix)
	_, _, err := postgres.query(&db, insert)
	testing.expect_value(t, err, nil)
	sync.sema_wait(&state.started)
	postgres.stop(&first)
	postgres.start(&second)
	defer postgres.stop(&second)
	call(&caller)
	finish(&caller)
	defer delete(caller.output)
	testing.expect_value(t, caller.output, `"taken"`)
}

@(test)
a_node_takes_no_more_than_max_sessions_and_none_of_agents_it_lacks :: proc(t: ^testing.T) {
	db: postgres.Database
	open(t, &db)
	defer close(&db)
	state: Stuck
	agent := codemode.supervised("waits", &state, waits)
	c := node(&db, {agent})
	c.max_sessions = 1
	postgres.start(&c)
	defer postgres.stop(&c)
	callers: [2]Caller
	for &caller, i in callers {
		caller = {
			cluster = &c,
			agent   = agent,
			id      = "a" if i == 0 else "b",
		}
		call(&caller)
	}
	sync.sema_wait(&state.started)
	time.sleep(200 * time.Millisecond)
	testing.expect_value(t, sync.atomic_load(&state.ran), 1)
	sync.sema_post(&state.go, 2)
	for &caller, i in callers {
		finish(&caller)
		testing.expect_value(t, caller.err, nil)
		testing.expect_value(t, caller.output, `"a"` if i == 0 else `"b"`)
		delete(caller.output)
	}
	unknown := agent
	unknown.name = "unknown"
	_, err := codemode.supervise(postgres.cluster_supervisor(&c), unknown, "c", 1, 100 * time.Millisecond)
	expect_kind(t, .Timed_Out, err)
}
