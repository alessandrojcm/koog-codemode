package postgres

import "core:crypto"
import "core:encoding/json"
import "core:fmt"
import "core:log"
import "core:mem"
import "core:os"
import "core:reflect"
import "core:strings"
import "core:sync"
import "core:thread"
import "core:time"

import "../codemode"

// Supervises sessions across machines: they are rows in the database, and every process that has started one of these
// takes sessions that nobody holds.
//
//	cluster := postgres.Cluster{db = &db, agents = {billing}}
//	postgres.start(&cluster)
//	defer postgres.stop(&cluster)
//	output, err := codemode.supervise(postgres.cluster_supervisor(&cluster), billing, "order-42", invoices)
//
// The process that runs a session holds a lease on it, which it renews. When the process dies the lease runs out, and
// the next one takes the session as its next attempt. A process that only seems dead may still run the old attempt: an
// attempt's number is its epoch, so journals and checkpoints refuse the old one's writes, and it is told to stop when it
// fails to renew its lease.
//
// A session that completed or failed stays that way: running it returns its output or failure. Delete its row to run it
// again. A process that only asks for sessions needn't start its cluster. Set the first fields; it must not be moved once
// started.
Cluster :: struct {
	db:           ^Database,
	// Those this process runs.
	agents:       []codemode.Supervised_Agent,
	// In a session's life; 0 is 3.
	max_attempts: int,
	// Whether a failed attempt is worth another; nil is `codemode.retryable`.
	retry:        proc(err: codemode.Error) -> bool,
	// The longest a dead process's session waits; 0 is 10 seconds.
	lease:        time.Duration,
	// How often to look for sessions; 0 is a second.
	poll:         time.Duration,
	// Run at once in this process; 0 is 100.
	max_sessions: int,
	// What the `node` column calls this process; empty is its process id and some random characters.
	name:         string,

	allocator:    mem.Allocator,
	mutex:        sync.Mutex,
	wake:         sync.Cond,
	woken:        bool,
	stop:         codemode.Stop,
	worker:       ^thread.Thread,
	// Only the worker touches it.
	held:         [dynamic]^Held,
}

// An attempt of a session that this process runs, or has just run.
@(private)
Held :: struct {
	cluster:    ^Cluster,
	agent:      codemode.Supervised_Agent,
	session_id: string,
	input_json: string,
	number:     i64,
	stop:       codemode.Stop,
	thread:     ^thread.Thread,
	// The agent has returned.
	ending:     bool,
	ended:      bool,
	lost:       bool,
}

@(private)
AWAIT :: 25 * time.Millisecond

// Starts taking sessions, on a thread of its own.
start :: proc(c: ^Cluster) {
	c.allocator = context.allocator
	c.held.allocator = c.allocator
	if c.max_attempts == 0 {
		c.max_attempts = codemode.DEFAULT_MAX_ATTEMPTS
	}
	if c.retry == nil {
		c.retry = codemode.retryable
	}
	if c.lease == 0 {
		c.lease = 10 * time.Second
	}
	if c.poll == 0 {
		c.poll = time.Second
	}
	if c.max_sessions == 0 {
		c.max_sessions = 100
	}
	random: [4]byte
	crypto.rand_bytes(random[:])
	name := c.name if c.name != "" else fmt.tprintf("%d-%08x", os.get_pid(), transmute(u32)random)
	c.name = strings.clone(name, c.allocator)
	c.worker = codemode.start_thread(c, work, context, c.allocator)
	assert(c.worker != nil, "no thread could be started")
}

// Tells this process's attempts to stop, waits for them, and gives their sessions up to the others.
stop :: proc(c: ^Cluster) {
	codemode.stop(&c.stop)
	poke(c)
	thread.destroy(c.worker)
	delete(c.held)
	delete(c.name, c.allocator)
	c.held = nil
	c.name = ""
	c.stop = {}
}

cluster_supervisor :: proc(c: ^Cluster) -> codemode.Supervisor {
	return {c, run_session}
}

@(private)
poke :: proc(c: ^Cluster) {
	sync.mutex_guard(&c.mutex)
	c.woken = true
	sync.cond_signal(&c.wake)
}

@(private)
run_session :: proc(
	data: rawptr,
	agent: codemode.Supervised_Agent,
	session_id, input_json: string,
	timeout: time.Duration,
	allocator: mem.Allocator,
) -> (
	output_json: string,
	err: codemode.Error,
) {
	c := (^Cluster)(data)
	started := time.tick_now()
	insert := with_tables(
		c.db,
		"INSERT INTO {sessions} (session_id, agent, input) VALUES ($1, $2, $3) ON CONFLICT (session_id) DO NOTHING",
	)
	query(c.db, insert, session_id, agent.name, input_json) or_return
	select := with_tables(c.db, "SELECT agent, status, output, failure, attempt FROM {sessions} WHERE session_id = $1")
	for poked := false; ; poked = true {
		rows, _ := query(c.db, select, session_id) or_return
		if len(rows) == 0 {
			return "", codemode.failure(.Store, "session %s was deleted", session_id)
		}
		row := rows[0]
		if owner := text(row[0]); owner != agent.name {
			return "", codemode.wrong_agent(session_id, owner, agent.name)
		}
		switch text(row[1]) {
		case "completed":
			return strings.clone(text(row[2]), allocator), nil
		case "failed":
			cause: struct {
				type, message: string,
			}
			_ = json.unmarshal_string(text(row[3]), &cause, allocator = context.temp_allocator)
			// One that another language wrote has a type of its own.
			kind := reflect.enum_from_name(codemode.Failure_Kind, cause.type) or_else .Died
			f := codemode.failure(kind, "%s", cause.message)
			return "", codemode.session_failed(session_id, int(number(row[4])), f)
		}
		if timeout > 0 && time.tick_since(started) >= timeout {
			return "", codemode.timed_out(session_id)
		}
		if !poked {
			poke(c)
		}
		time.sleep(AWAIT)
	}
}

// ---------- The worker ----------

@(private)
work :: proc(c: ^Cluster) {
	renew_every := max(c.lease / 3, time.Millisecond)
	polled, renewed: time.Tick
	for !codemode.stopping(&c.stop) {
		reap(c)
		if time.tick_since(renewed) >= renew_every {
			renew(c)
			renewed = time.tick_now()
		}
		take_sessions(c)
		polled = time.tick_now()
		free_all(context.temp_allocator)

		sync.mutex_guard(&c.mutex)
		for !c.woken {
			left := min(c.poll - time.tick_since(polled), renew_every - time.tick_since(renewed))
			if left <= 0 || !sync.cond_wait_with_timeout(&c.wake, &c.mutex, left) {
				break
			}
		}
		c.woken = false
	}
	for held in c.held {
		thread.destroy(held.thread)
		free_held(c, held)
	}
	clear(&c.held)
}

@(private)
free_held :: proc(c: ^Cluster, held: ^Held) {
	delete(held.session_id, c.allocator)
	delete(held.input_json, c.allocator)
	free(held, c.allocator)
}

@(private)
reap :: proc(c: ^Cluster) {
	for i := len(c.held) - 1; i >= 0; i -= 1 {
		held := c.held[i]
		if sync.atomic_load(&held.ended) {
			thread.destroy(held.thread)
			free_held(c, held)
			unordered_remove(&c.held, i)
		}
	}
}

// A PostgreSQL array of `items`, in the temporary allocator.
@(private)
array :: proc(items: []string) -> string {
	b := strings.builder_make(context.temp_allocator)
	strings.write_byte(&b, '{')
	for item, i in items {
		strings.write_string(&b, "," if i > 0 else "")
		strings.write_byte(&b, '"')
		for j in 0 ..< len(item) {
			if item[j] == '"' || item[j] == '\\' {
				strings.write_byte(&b, '\\')
			}
			strings.write_byte(&b, item[j])
		}
		strings.write_byte(&b, '"')
	}
	strings.write_byte(&b, '}')
	return strings.to_string(b)
}

// The database being away must not take the process's sessions down: what isn't written now, a lease running out makes up
// for.
@(private)
try :: proc(c: ^Cluster, sql: string, params: ..Value) -> Rows {
	rows, _, err := query(c.db, with_tables(c.db, sql), ..params)
	if f, failed := err.(codemode.Failure); failed {
		log.warnf("Supervising sessions: %s", codemode.failure_message(&f))
	}
	return rows
}

// A session whose last attempt's lease ran out has none left: fail it. Otherwise it is ours, for one more attempt.
// SKIP LOCKED lets processes that look at once take different ones.
@(private)
take_sessions :: proc(c: ^Cluster) {
	FREE ::
		"status = 'running' AND (lease_until IS NULL OR lease_until < now()) AND agent = ANY($1::text[]) " +
		"AND session_id <> ALL($2::text[])"
	names := make([dynamic]string, context.temp_allocator)
	for agent in c.agents {
		append(&names, agent.name)
	}
	mine := make([dynamic]string, context.temp_allocator)
	for held in c.held {
		if !held.lost {
			append(&mine, held.session_id)
		}
	}
	try(
		c,
		"UPDATE {sessions} SET status = 'failed', failure = $4 WHERE " + FREE + " AND attempt >= $3::bigint",
		array(names[:]),
		array(mine[:]),
		i64(c.max_attempts),
		`{"type":"Died","message":"its node died, and it had no attempts left"}`,
	)
	room := max(c.max_sessions - len(c.held), 0)
	rows := try(
		c,
		`UPDATE {sessions} SET attempt = attempt + 1, node = $4,
		  lease_until = now() + $5::bigint * interval '1 millisecond'
		WHERE session_id IN (
		  SELECT session_id FROM {sessions} WHERE ` +
		FREE +
		` AND attempt < $3::bigint LIMIT $6::bigint FOR UPDATE SKIP LOCKED
		)
		RETURNING session_id, agent, input, attempt`,
		array(names[:]),
		array(mine[:]),
		i64(c.max_attempts),
		c.name,
		i64(c.lease / time.Millisecond),
		i64(room),
	)
	for row in rows {
		held := new(Held, c.allocator)
		held.cluster = c
		held.session_id = strings.clone(text(row[0]), c.allocator)
		held.input_json = strings.clone(text(row[2]), c.allocator)
		held.number = number(row[3])
		held.stop.outer = &c.stop
		for agent in c.agents {
			if agent.name == text(row[1]) {
				held.agent = agent
			}
		}
		if held.number > 1 {
			log.infof("Session %s is taken over as attempt %d", held.session_id, held.number)
		}
		held.thread = codemode.start_thread(held, run_attempt, context, c.allocator)
		if held.thread == nil {
			log.errorf("No thread could be started for session %s", held.session_id)
			free_held(c, held)
			continue
		}
		append(&c.held, held)
	}
}

@(private)
renew :: proc(c: ^Cluster) {
	names := make([dynamic]string, context.temp_allocator)
	numbers := make([dynamic]string, context.temp_allocator)
	for held in c.held {
		if !held.lost && !sync.atomic_load(&held.ending) {
			append(&names, held.session_id)
			append(&numbers, fmt.tprint(held.number))
		}
	}
	if len(names) == 0 {
		return
	}
	sql := with_tables(
		c.db,
		`UPDATE {sessions} AS s SET lease_until = now() + $3::bigint * interval '1 millisecond'
		FROM unnest($1::text[], $2::bigint[]) AS held (session_id, attempt)
		WHERE s.session_id = held.session_id AND s.attempt = held.attempt AND s.status = 'running' AND s.node = $4
		RETURNING s.session_id`,
	)
	rows, _, err := query(c.db, sql, array(names[:]), array(numbers[:]), i64(c.lease / time.Millisecond), c.name)
	if f, failed := err.(codemode.Failure); failed {
		// If this lasts, the lease runs out and another process takes over; the epochs keep this one's writes out.
		log.warnf("Could not renew session leases: %s", codemode.failure_message(&f))
		return
	}
	next: for held in c.held {
		for row in rows {
			if text(row[0]) == held.session_id {
				continue next
			}
		}
		if !held.lost && !sync.atomic_load(&held.ending) {
			log.warnf("Session %s has another owner; stopping attempt %d", held.session_id, held.number)
			held.lost = true
			codemode.stop(&held.stop)
		}
	}
}

@(private)
run_attempt :: proc(held: ^Held) {
	c := held.cluster
	attempt := codemode.Attempt {
		session_id = held.session_id,
		number     = int(held.number),
		epoch      = held.number,
		stop       = &held.stop,
	}
	output, err := held.agent.run(held.agent.data, held.input_json, attempt)
	sync.atomic_store(&held.ending, true)

	// Only as long as the session is still this attempt's.
	OURS :: " WHERE session_id = $1 AND attempt = $2::bigint AND status = 'running'"
	f, failed := err.(codemode.Failure)
	if !failed {
		try(c, "UPDATE {sessions} SET status = 'completed', output = $3" + OURS, held.session_id, held.number, output)
	} else {
		kind := f.cause if f.kind == .Session_Failed else f.kind
		b := strings.builder_make(context.temp_allocator)
		fmt.sbprintf(&b, `{{"type":"%v","message":%s}}`, kind, codemode.quote(codemode.failure_message(&f)))
		// One that was told to stop with the cluster is for another process to take.
		again := codemode.stopping(&c.stop) || (held.number < i64(c.max_attempts) && c.retry(err))
		set :=
			"UPDATE {sessions} SET lease_until = NULL, failure = $3" if again else "UPDATE {sessions} SET status = 'failed', failure = $3"
		sql := strings.concatenate({set, OURS}, context.temp_allocator)
		try(c, sql, held.session_id, held.number, strings.to_string(b))
	}
	sync.atomic_store(&held.ended, true)
	poke(c)
}
