package contract

import "base:runtime"
import "core:fmt"
import "core:slice"
import "core:strings"
import "core:sync"
import "core:testing"
import "core:thread"
import "core:time"

import "../codemode"
import "../internal"

@(private)
header :: proc(run_id: string) -> codemode.Journal_Header {
	return {run_id, "hash", 42, 1_700_000_000_000, "run_code"}
}

@(private)
call :: proc(index: i64, tool := "plus") -> codemode.Recorded_Call {
	args := fmt.tprintf(`{{"a":%d,"b":1}}`, index)
	return {index, index, tool, args, {fmt.tprint(index + 1), false}}
}

@(private)
Stores :: struct {
	t:            ^testing.T,
	store, other: codemode.Journal_Store,
}

// Checks two stores over one backend, which holds no journals, against the `codemode.Journal_Store` contract. They are
// as two machines have them.
journal_store_contract :: proc(t: ^testing.T, store, other: codemode.Journal_Store) {
	s := Stores{t, store, other}
	claiming(s)
	explicit_epochs(s)
	calls_come_back(s)
	stale_writes(s)
	repeated_indexes(s)
	finished_runs(s)
	listing(s)
	deleting(s)
	deleting_by_age(s)
	concurrent_claims(s)
	for round in 0 ..< 20 {
		takeover(s, round)
		race(s, round)
		delete_race(s, round)
	}
}

@(private)
read :: proc(s: Stores, run_id: string, loc := #caller_location) -> Maybe(codemode.Journal) {
	journal, err := s.store.read(s.store.data, run_id, context.temp_allocator)
	testing.expect_value(s.t, err, nil, loc)
	return journal
}

@(private)
claim :: proc(
	s: Stores,
	h: codemode.Journal_Header,
	epoch: Maybe(i64) = nil,
	loc := #caller_location,
) -> codemode.Journal {
	journal, err := s.store.claim(s.store.data, h, epoch, context.temp_allocator)
	testing.expect_value(s.t, err, nil, loc)
	return journal
}

@(private)
record :: proc(s: Stores, run_id: string, epoch: i64, c: codemode.Recorded_Call) -> codemode.Error {
	return s.store.record_call(s.store.data, run_id, epoch, c)
}

@(private)
complete :: proc(s: Stores, run_id: string, epoch: i64, result_json: string) -> codemode.Error {
	return s.store.complete(s.store.data, run_id, epoch, result_json)
}

@(private)
expect_kind :: proc(t: ^testing.T, err: codemode.Error, kind: codemode.Failure_Kind, loc := #caller_location) {
	got, failed := codemode.kind_of(err)
	testing.expectf(t, failed && got == kind, "should have failed as %v, got %v", kind, err, loc = loc)
}

@(private)
expect_calls :: proc(
	t: ^testing.T,
	journal: codemode.Journal,
	calls: []codemode.Recorded_Call,
	loc := #caller_location,
) {
	testing.expectf(t, slice.equal(journal.calls, calls), "calls are %v, not %v", journal.calls, calls, loc = loc)
}

@(private)
claiming :: proc(s: Stores) {
	testing.expect(s.t, read(s, "claim") == nil, "a run never claimed has no journal")
	first := claim(s, header("claim"))
	testing.expect_value(s.t, first.header, header("claim"))
	testing.expect_value(s.t, first.epoch, 1)
	testing.expect_value(s.t, first.result_json, nil)
	expect_calls(s.t, first, {})

	testing.expect_value(s.t, record(s, "claim", 1, call(0)), nil)
	changed := codemode.Journal_Header{"claim", "other", 7, 1, "other"}
	again := claim(s, changed)
	testing.expect_value(s.t, again.header, header("claim"))
	testing.expect_value(s.t, again.epoch, 2)
	expect_calls(s.t, again, {call(0)})

	nameless := header("nameless")
	nameless.code_mode_tool = ""
	testing.expect_value(s.t, claim(s, nameless).header, nameless)
}

@(private)
explicit_epochs :: proc(s: Stores) {
	refused :: proc(s: Stores, epoch: i64, loc := #caller_location) {
		_, err := s.store.claim(s.store.data, header("epochs"), epoch, context.temp_allocator)
		expect_kind(s.t, err, .Fenced_Out, loc)
	}
	refused(s, 0)
	refused(s, -5)
	testing.expect(s.t, read(s, "epochs") == nil, "a refused claim leaves no journal")
	testing.expect_value(s.t, claim(s, header("epochs"), 3).epoch, 3)
	refused(s, 3)
	refused(s, 2)
	testing.expect_value(s.t, claim(s, header("epochs"), 5).epoch, 5)
}

@(private)
calls_come_back :: proc(s: Stores) {
	claim(s, header("calls"))
	calls := []codemode.Recorded_Call {
		{2, 0, "plus", `{"a":0}`, {"1", false}},
		{0, 1, "plus", `{}`, {"bad \x00 input ☃", true}},
		{1, 2, "plus", `{}`, {`{"b":1,"a":"\u0000"}`, false}},
	}
	for c in calls {
		testing.expect_value(s.t, record(s, "calls", 1, c), nil)
	}
	expect_calls(s.t, read(s, "calls").? or_else {}, calls)
	expect_calls(s.t, claim(s, header("calls")), calls)
}

@(private)
stale_writes :: proc(s: Stores) {
	claim(s, header("stale"))
	testing.expect_value(s.t, record(s, "stale", 1, call(0)), nil)
	claim(s, header("stale"))
	for epoch in ([]i64{1, 3}) {
		expect_kind(s.t, record(s, "stale", epoch, call(1)), .Fenced_Out)
		expect_kind(s.t, complete(s, "stale", epoch, `"done"`), .Fenced_Out)
	}
	expect_calls(s.t, read(s, "stale").? or_else {}, {call(0)})
	testing.expect_value(s.t, record(s, "stale", 2, call(1)), nil)

	expect_kind(s.t, record(s, "missing", 1, call(0)), .Journal)
	expect_kind(s.t, complete(s, "missing", 1, `"done"`), .Journal)
	testing.expect(s.t, read(s, "missing") == nil, "a refused write leaves no journal")
}

@(private)
repeated_indexes :: proc(s: Stores) {
	claim(s, header("repeated"))
	testing.expect_value(s.t, record(s, "repeated", 1, call(0)), nil)
	same_delivery, same_call := call(0), call(1)
	same_delivery.call_index = 5
	same_call.call_index = 0
	expect_kind(s.t, record(s, "repeated", 1, same_delivery), .Journal)
	expect_kind(s.t, record(s, "repeated", 1, same_call), .Journal)
	testing.expect_value(s.t, record(s, "repeated", 1, call(1)), nil)
	expect_calls(s.t, read(s, "repeated").? or_else {}, {call(0), call(1)})
}

@(private)
finished_runs :: proc(s: Stores) {
	claim(s, header("finished"))
	testing.expect_value(s.t, record(s, "finished", 1, call(0)), nil)
	testing.expect_value(s.t, complete(s, "finished", 1, "done \x00"), nil)
	expect_kind(s.t, record(s, "finished", 1, call(1)), .Fenced_Out)
	expect_kind(s.t, complete(s, "finished", 1, "again"), .Fenced_Out)
	journal := claim(s, header("finished"))
	testing.expect_value(s.t, journal.result_json, "done \x00")
	expect_calls(s.t, journal, {call(0)})
	expect_kind(s.t, record(s, "finished", journal.epoch, call(1)), .Fenced_Out)
}

@(private)
listed :: proc(s: Stores, prefix: string, loc := #caller_location) -> string {
	ids, err := s.store.list_run_ids(s.store.data, prefix, context.temp_allocator)
	testing.expect_value(s.t, err, nil, loc)
	slice.sort(ids)
	return strings.join(ids, " ", context.temp_allocator)
}

@(private)
listing :: proc(s: Stores) {
	ids := []string{"l:s10:a", "l:s1:a", "l:s1:b", "l_b", "lxb", "l%b", "l*b", "l?b", "l[b]", `l\b`, "l{b}"}
	for id in ids {
		claim(s, header(id))
	}
	testing.expect_value(s.t, listed(s, "l:s1:"), "l:s1:a l:s1:b")
	testing.expect_value(s.t, listed(s, "l:s1"), "l:s10:a l:s1:a l:s1:b")
	testing.expect_value(s.t, listed(s, "l:s3:"), "")
	for id in ids {
		testing.expect_value(s.t, listed(s, id), id)
	}
	testing.expect(s.t, strings.contains(listed(s, ""), "l:s1:a"), "an empty prefix is every run")
}

@(private)
deleting :: proc(s: Stores) {
	remove :: proc(s: Stores, run_id: string) -> (bool, codemode.Error) {
		return s.store.delete(s.store.data, run_id)
	}
	deleted, err := remove(s, "delete")
	testing.expect(s.t, !deleted && err == nil, "a run never claimed isn't deleted")
	claim(s, header("delete"), 4)
	testing.expect_value(s.t, record(s, "delete", 4, call(0)), nil)
	_, err = remove(s, "delete")
	expect_kind(s.t, err, .Journal)
	testing.expect_value(s.t, complete(s, "delete", 4, `"done"`), nil)
	claim(s, header("delete0"))
	deleted, err = remove(s, "delete")
	testing.expect(s.t, deleted && err == nil, "a finished run is deleted")
	testing.expect_value(s.t, listed(s, "delete"), "delete0")
	expect_kind(s.t, record(s, "delete", 4, call(1)), .Journal)

	other := header("delete")
	other.random_seed = 7
	again := claim(s, other)
	testing.expect_value(s.t, again.header, other)
	testing.expect_value(s.t, again.epoch, 1)
	expect_calls(s.t, again, {})
	testing.expect_value(s.t, record(s, "delete", 1, call(0)), nil)
}

@(private)
deleting_by_age :: proc(s: Stores) {
	remove :: proc(s: Stores, prefix: string, before: i64, loc := #caller_location) -> string {
		ids, err := s.store.delete_finished_before(s.store.data, prefix, before, context.temp_allocator)
		testing.expect_value(s.t, err, nil, loc)
		slice.sort(ids)
		return strings.join(ids, " ", context.temp_allocator)
	}
	Case :: struct {
		id:       string,
		started:  i64,
		finished: bool,
	}
	for c in ([]Case{{"g:s:old", 100, true}, {"g:s:edge", 200, true}, {"g:s:on", 100, false}, {"g:t:old", 100, true}}) {
		h := header(c.id)
		h.started_at_ms = c.started
		claim(s, h)
		testing.expect_value(s.t, record(s, c.id, 1, call(0)), nil)
		if c.finished {
			testing.expect_value(s.t, complete(s, c.id, 1, `"done"`), nil)
		}
	}
	testing.expect_value(s.t, remove(s, "g:s:", 200), "g:s:old")
	testing.expect_value(s.t, remove(s, "g:", 201), "g:s:edge g:t:old")
	testing.expect_value(s.t, listed(s, "g:"), "g:s:on")
}

// Runs `body` with each of `data`, all at once.
@(private)
at_once :: proc(data: []$T, $body: proc(data: ^T)) {
	threads := make([dynamic]^thread.Thread, context.temp_allocator)
	for &item in data {
		append(&threads, internal.start_thread(&item, body, context, context.allocator))
	}
	for t in threads {
		thread.destroy(t)
	}
}

@(private)
concurrent_claims :: proc(s: Stores) {
	Claim :: struct {
		store: codemode.Journal_Store,
		epoch: i64,
	}
	claims: [32]Claim
	for &c, i in claims {
		c.store = s.store if i % 2 == 0 else s.other
	}
	at_once(claims[:], proc(c: ^Claim) {
		journal, _ := c.store.claim(c.store.data, header("claims"), nil, context.temp_allocator)
		c.epoch = journal.epoch
	})
	slice.sort_by(claims[:], proc(a, b: Claim) -> bool {return a.epoch < b.epoch})
	for c, i in claims {
		testing.expect_value(s.t, c.epoch, i64(i + 1))
	}
}

// What a machine does as the owner of a run: claim it, record calls after those it holds, then finish, until it is
// fenced out.
@(private)
Owner :: struct {
	store:    codemode.Journal_Store,
	run_id:   string,
	name:     string,
	delay:    time.Duration,
	// Only claims, or only deletes.
	claims:   bool,
	deletes:  bool,
	// Set for an owner that has claimed already.
	epoch:    i64,
	recorded: int,
	finished: bool,
	deleted:  bool,
}

@(private)
own :: proc(o: ^Owner) {
	time.sleep(o.delay)
	if o.deletes {
		o.deleted, _ = o.store.delete(o.store.data, o.run_id)
		return
	}
	held := 0
	if o.epoch == 0 {
		journal, err := o.store.claim(o.store.data, header(o.run_id), nil, context.temp_allocator)
		if o.claims || err != nil || journal.result_json != nil {
			return
		}
		held = len(journal.calls)
		o.epoch = journal.epoch
	}
	for i in held ..< held + 5 {
		if o.store.record_call(o.store.data, o.run_id, o.epoch, call(i64(i), o.name)) != nil {
			return
		}
		o.recorded += 1
	}
	o.finished = o.store.complete(o.store.data, o.run_id, o.epoch, fmt.tprintf("%q", o.name)) == nil
}

// A stale owner's writes land before a takeover, or not at all.
@(private)
takeover :: proc(s: Stores, round: int) {
	runtime.DEFAULT_TEMP_ALLOCATOR_TEMP_GUARD()
	id := fmt.tprintf("takeover-%d", round)
	claim(s, header(id))
	owners := []Owner {
		{store = s.store, run_id = id, name = "a", epoch = 1},
		{store = s.other, run_id = id, claims = true, delay = time.Duration(round % 4) * 300 * time.Microsecond},
	}
	at_once(owners, own)
	journal := read(s, id).? or_else {}
	testing.expect_value(s.t, journal.epoch, 2)
	testing.expect_value(s.t, len(journal.calls), owners[0].recorded)
	testing.expect_value(s.t, journal.result_json != nil, owners[0].finished)
}

// Of two machines racing over a run, one finishes it.
@(private)
race :: proc(s: Stores, round: int) {
	runtime.DEFAULT_TEMP_ALLOCATOR_TEMP_GUARD()
	id := fmt.tprintf("race-%d", round)
	owners := []Owner{{store = s.store, run_id = id, name = "a"}, {store = s.other, run_id = id, name = "b"}}
	at_once(owners, own)
	journal := read(s, id).? or_else {}
	testing.expect(s.t, owners[0].finished != owners[1].finished, "one owner should have finished")
	winner := owners[0].name if owners[0].finished else owners[1].name
	testing.expect_value(s.t, journal.result_json, fmt.tprintf("%q", winner))
	for owner in owners {
		recorded := 0
		for c, i in journal.calls {
			testing.expect_value(s.t, c.delivery_index, i64(i))
			recorded += 1 if c.tool == owner.name else 0
		}
		testing.expect_value(s.t, recorded, owner.recorded)
	}
}

// A delete racing a claim leaves the run gone, or started again.
@(private)
delete_race :: proc(s: Stores, round: int) {
	runtime.DEFAULT_TEMP_ALLOCATOR_TEMP_GUARD()
	id := fmt.tprintf("deleted-%d", round)
	claim(s, header(id))
	testing.expect_value(s.t, complete(s, id, 1, `"done"`), nil)
	owners := []Owner{{store = s.store, run_id = id, deletes = true}, {store = s.other, run_id = id, claims = true}}
	at_once(owners, own)
	testing.expect(s.t, owners[0].deleted, "the finished run should be deleted")
	if journal, exists := read(s, id).?; exists {
		testing.expect_value(s.t, journal.epoch, 1)
		testing.expect_value(s.t, journal.result_json, nil)
	}
}

// ---------- Snapshots ----------

// Checks a store that holds no snapshots against the `codemode.Snapshot_Store` contract.
snapshot_store_contract :: proc(t: ^testing.T, store: codemode.Snapshot_Store) {
	snapshot :: proc(delivered: u64, run_id := "run-1", build := "a") -> codemode.Stored_Snapshot {
		bytes := transmute([]byte)fmt.tprintf("state %d", delivered)
		return {run_id, build, {delivered, bytes}}
	}
	put :: proc(t: ^testing.T, store: codemode.Snapshot_Store, s: codemode.Stored_Snapshot, loc := #caller_location) {
		testing.expect_value(t, store.put(store.data, s), nil, loc)
	}
	expect :: proc(
		t: ^testing.T,
		store: codemode.Snapshot_Store,
		run_id, build: string,
		want: Maybe(codemode.Stored_Snapshot),
		loc := #caller_location,
	) {
		latest, err := store.latest(store.data, run_id, build, context.temp_allocator)
		testing.expect_value(t, err, nil, loc)
		got, found := latest.?
		wanted, wants := want.?
		testing.expect_value(t, found, wants, loc)
		testing.expect_value(t, got.run_id, wanted.run_id, loc)
		testing.expect_value(t, got.build, wanted.build, loc)
		testing.expect_value(t, got.delivered, wanted.delivered, loc)
		testing.expect(t, slice.equal(got.bytes, wanted.bytes), "the bytes should be those put", loc = loc)
	}

	expect(t, store, "run-1", "a", nil)
	large := snapshot(4)
	large.bytes = make([]byte, 300_000, context.temp_allocator)
	for &b, i in large.bytes {
		b = byte(i)
	}
	put(t, store, large)
	expect(t, store, "run-1", "a", large)

	// The one with the most results is kept, and the first of equals.
	put(t, store, snapshot(12))
	put(t, store, snapshot(8))
	equal := snapshot(12)
	equal.bytes = transmute([]byte)string("another state")
	put(t, store, equal)
	expect(t, store, "run-1", "a", snapshot(12))

	Put :: struct {
		store:    codemode.Snapshot_Store,
		snapshot: codemode.Stored_Snapshot,
	}
	puts: [32]Put
	for &p, i in puts {
		p = {store, snapshot(u64((i * 7) % 32 + 13))}
	}
	at_once(puts[:], proc(p: ^Put) {p.store.put(p.store.data, p.snapshot)})
	expect(t, store, "run-1", "a", snapshot(44))

	put(t, store, snapshot(9, build = "b"))
	put(t, store, snapshot(6, run_id = "other"))
	expect(t, store, "run-1", "b", snapshot(9, build = "b"))
	testing.expect_value(t, store.delete(store.data, "run-1"), nil)
	testing.expect_value(t, store.delete(store.data, "missing"), nil)
	expect(t, store, "run-1", "a", nil)
	expect(t, store, "run-1", "b", nil)
	expect(t, store, "other", "a", snapshot(6, run_id = "other"))
	put(t, store, snapshot(2))
	expect(t, store, "run-1", "a", snapshot(2))
}

// ---------- Checkpoints ----------

// Checks a store that holds no sessions against the `codemode.Checkpoint_Store` contract.
checkpoint_store_contract :: proc(t: ^testing.T, store: codemode.Checkpoint_Store) {
	MESSAGES :: `[{"role":"user","content":"hi \u0000"}]`
	claimed :: proc(
		t: ^testing.T,
		store: codemode.Checkpoint_Store,
		epoch: i64,
		want: Maybe(string),
		loc := #caller_location,
	) {
		messages, err := store.claim(store.data, "s", epoch, context.temp_allocator)
		testing.expect_value(t, err, nil, loc)
		testing.expect_value(t, messages, want, loc)
	}
	expect_kind(t, store.save(store.data, "s", 1, MESSAGES), .Fenced_Out)
	claimed(t, store, 1, nil)
	testing.expect_value(t, store.save(store.data, "s", 1, MESSAGES), nil)
	claimed(t, store, 1, MESSAGES)
	claimed(t, store, 2, MESSAGES)
	expect_kind(t, store.save(store.data, "s", 1, "[]"), .Fenced_Out)
	_, err := store.claim(store.data, "s", 1, context.temp_allocator)
	expect_kind(t, err, .Fenced_Out)
	claimed(t, store, 2, MESSAGES)
	testing.expect_value(t, store.delete(store.data, "s"), nil)
	claimed(t, store, 1, nil)
}

// ---------- Supervisors ----------

// What the contract's agent was told and did.
@(private)
Probe :: struct {
	t:        ^testing.T,
	mutex:    sync.Mutex,
	attempts: [dynamic]codemode.Attempt,
	running:  map[string]int,
	gate:     sync.Sema,
}

@(private)
Probe_Input :: struct {
	do_:  string `json:"do"`,
	text: string,
}

// The agent to give a supervisor under `supervisor_contract`, which must be able to run it.
PROBE_NAME :: "contract"

@(private)
the_probe: Probe

// The contract's agent. It is one for the whole process, so run one contract at a time.
probe_agent :: proc() -> codemode.Supervised_Agent {
	return codemode.supervised(PROBE_NAME, &the_probe, probe)
}

@(private)
probe :: proc(p: ^Probe, input: Probe_Input, attempt: codemode.Attempt) -> (output: string, err: codemode.Error) {
	{
		sync.mutex_guard(&p.mutex)
		kept := attempt
		kept.session_id = strings.clone(attempt.session_id, p.attempts.allocator)
		append(&p.attempts, kept)
		testing.expect(p.t, p.running[kept.session_id] == 0, "two attempts of a session overlapped")
		p.running[kept.session_id] += 1
	}
	defer {
		sync.mutex_guard(&p.mutex)
		p.running[attempt.session_id] -= 1
	}
	switch input.do_ {
	case "fail twice":
		if attempt.number < 3 {
			return "", codemode.failure(.Died, "again")
		}
	case "wait":
		sync.sema_wait(&p.gate)
	case "Fenced_Out":
		return "", codemode.failure(.Fenced_Out, "never mind")
	case "Program_Mismatch":
		return "", codemode.failure(.Program_Mismatch, "never mind")
	case "Replay_Diverged":
		return "", codemode.failure(.Replay_Diverged, "never mind")
	case "Setup":
		return "", codemode.failure(.Setup, "never mind")
	case "fail":
		return "", codemode.failure(.Died, "retry me")
	}
	return strings.to_upper(input.text, context.temp_allocator), nil
}

// The attempts of `session_id` so far.
@(private)
attempts_of :: proc(session_id: string) -> []codemode.Attempt {
	sync.mutex_guard(&the_probe.mutex)
	found := make([dynamic]codemode.Attempt, context.temp_allocator)
	for attempt in the_probe.attempts {
		if attempt.session_id == session_id {
			append(&found, attempt)
		}
	}
	return found[:]
}

@(private)
run_probe :: proc(
	s: codemode.Supervisor,
	agent: codemode.Supervised_Agent,
	id, do_: string,
	text := "hello",
	timeout := 10 * time.Second,
) -> (
	string,
	codemode.Error,
) {
	return codemode.supervise(s, agent, id, Probe_Input{do_, text}, timeout, context.temp_allocator)
}

// Checks a supervisor that runs `probe_agent()`, with at most 3 attempts, against the `codemode.Supervisor` contract, in
// runs where no machine dies.
supervisor_contract :: proc(t: ^testing.T, supervisor: codemode.Supervisor) {
	the_probe = {
		t = t,
	}
	the_probe.attempts.allocator = context.allocator
	defer {
		for attempt in the_probe.attempts {
			delete(attempt.session_id)
		}
		delete(the_probe.attempts)
		delete(the_probe.running)
	}
	agent := probe_agent()

	// A session runs once, and completed gives its output without running.
	for text in ([]string{"hello", "other"}) {
		output, err := run_probe(supervisor, agent, "complete", "", text)
		testing.expect_value(t, err, nil)
		testing.expect_value(t, output, `"HELLO"`)
	}
	testing.expect_value(t, len(attempts_of("complete")), 1)

	// A failed attempt is followed by another.
	output, err := run_probe(supervisor, agent, "retried", "fail twice")
	testing.expect_value(t, err, nil)
	testing.expect_value(t, output, `"HELLO"`)
	attempts := attempts_of("retried")
	testing.expect_value(t, len(attempts), 3)
	for attempt, i in attempts {
		testing.expect_value(t, attempt.number, i + 1)
		epoch, has_epoch := attempt.epoch.?
		testing.expect(t, !has_epoch || epoch == i64(i + 1), "an epoch is the attempt's number")
	}

	// Callers of a running session attach to it, and one that times out leaves it running.
	_, err = run_probe(supervisor, agent, "shared", "wait", timeout = 300 * time.Millisecond)
	expect_kind(t, err, .Timed_Out)
	Caller :: struct {
		supervisor: codemode.Supervisor,
		agent:      codemode.Supervised_Agent,
		id:         string,
		ok:         bool,
	}
	callers: [4]Caller
	for &c in callers {
		c = {supervisor, agent, "shared", false}
	}
	sync.sema_post(&the_probe.gate)
	at_once(callers[:], proc(c: ^Caller) {
		output, err := run_probe(c.supervisor, c.agent, c.id, "wait", "ignored")
		c.ok = err == nil && output == `"HELLO"`
	})
	for c in callers {
		testing.expect(t, c.ok, "every caller should get the session's output")
	}
	testing.expect_value(t, len(attempts_of("shared")), 1)

	// What another attempt can't mend ends the session after one.
	for kind in ([]string{"Fenced_Out", "Program_Mismatch", "Replay_Diverged", "Setup"}) {
		_, err = run_probe(supervisor, agent, kind, kind)
		expect_failed(t, err, 1, "never mind")
		testing.expect_value(t, len(attempts_of(kind)), 1)
	}

	// A session out of attempts fails, and so does a later run of it.
	_, err = run_probe(supervisor, agent, "out", "fail")
	expect_failed(t, err, 3, "retry me")
	testing.expect_value(t, len(attempts_of("out")), 3)
	_, err = run_probe(supervisor, agent, "out", "fail")
	expect_failed(t, err, 3, "retry me")

	// Different sessions run at the same time.
	both := []Caller{{supervisor, agent, "one", false}, {supervisor, agent, "two", false}}
	opener := internal.start_thread(&the_probe, proc(p: ^Probe) {
			for len(attempts_of("one")) == 0 || len(attempts_of("two")) == 0 {
				time.sleep(time.Millisecond)
			}
			sync.sema_post(&p.gate, 2)
		}, context, context.allocator)
	at_once(both, proc(c: ^Caller) {
		_, err := run_probe(c.supervisor, c.agent, c.id, "wait")
		c.ok = err == nil
	})
	thread.destroy(opener)
	testing.expect(t, both[0].ok && both[1].ok, "both sessions should complete")

	// A session belongs to one agent.
	other := agent
	other.name = "other"
	_, err = run_probe(supervisor, other, "complete", "")
	expect_kind(t, err, .Setup)
}

@(private)
expect_failed :: proc(t: ^testing.T, err: codemode.Error, attempts: int, cause: string, loc := #caller_location) {
	expect_kind(t, err, .Session_Failed, loc)
	f := err.(codemode.Failure) or_else {}
	testing.expect_value(t, f.attempts, attempts, loc)
	testing.expect(t, strings.contains(f.message, cause), "the message should say why", loc = loc)
}
