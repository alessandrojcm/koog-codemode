package codemode

import "core:encoding/json"
import "core:mem"
import "core:strings"
import "core:sync"
import "core:thread"
import "core:time"

import "../internal"

// Runs agent sessions to completion across crashes: when an attempt fails, or the machine running it dies, the session
// is run again with a higher attempt number, and resumes from what it keeps: its checkpoint (`run_agent`) and its
// programs' journals (`Durable`). `Local_Supervisor` retries in this process, the `postgres` package's `Cluster` on any
// machine that shares a database. Both keep to this:
//
// - A session's attempt numbers only increase, and at most one attempt is current.
// - Running a session that is running or has completed attaches to it: it gives the same output, and never a second copy.
// - A caller that times out leaves the session running.
Supervisor :: struct {
	data: rawptr,
	// Runs `agent` on `input_json` as session `session_id`, and waits for its output, in `allocator`. A `timeout` of 0
	// is none; one that runs out is `.Timed_Out`. `.Session_Failed` is a session the supervisor gave up on.
	run:  proc(
		data: rawptr,
		agent: Supervised_Agent,
		session_id, input_json: string,
		timeout: time.Duration,
		allocator: mem.Allocator,
	) -> (
		output_json: string,
		err: Error,
	),
}

// The attempt a session runs as; pass it on to `run` or `run_agent`.
Attempt :: struct {
	session_id: string,
	number:     int,
	// What its durable runs claim their journals with: the attempt's number if two attempts could overlap, on different
	// machines, so that the later fences out the earlier; nil, for the journal's next, if they can't.
	epoch:      Maybe(i64),
	// Set when the attempt must end: its program run then stops at its next tool call. A thread can't be killed, so an
	// agent that does long work of its own should look at it too.
	stop:       ^Stop,
}

// What a supervisor runs a session with. Every machine that may run its sessions needs an agent of the same name. Make
// one with `supervised`.
Supervised_Agent :: struct {
	name: string,
	data: rawptr,
	// The output is in the temporary allocator.
	run:  proc(data: rawptr, input_json: string, attempt: Attempt) -> (output_json: string, err: Error),
}

// Makes a supervised agent of `run`, whose input and output are JSON on the way:
//
//	codemode.supervised("billing", &app, proc(app: ^App, invoices: []int, attempt: codemode.Attempt) -> (Bill, codemode.Error) {...})
supervised :: proc(name: string, data: ^$D, $run: proc(data: ^D, input: $I, attempt: Attempt) -> ($O, Error)) -> Supervised_Agent {
	return {
		name = name,
		data = data,
		run = proc(data: rawptr, input_json: string, attempt: Attempt) -> (output_json: string, err: Error) {
			input: I
			if e := json.unmarshal_string(input_json, &input, allocator = context.temp_allocator); e != nil {
				return "", failure(.Setup, "session %s's input is no %v: %v", attempt.session_id, typeid_of(I), e)
			}
			output := run((^D)(data), input, attempt) or_return
			text, e := json.marshal(output, JSON_OPTIONS, context.temp_allocator)
			if e != nil {
				return "", failure(.Setup, "session %s's output can't be written as JSON: %v", attempt.session_id, e)
			}
			return string(text), nil
		},
	}
}

// Runs a session with `supervisor`, as `Supervisor.run` does, `input` being anything `core:encoding/json` marshals.
supervise :: proc(
	supervisor: Supervisor,
	agent: Supervised_Agent,
	session_id: string,
	input: any,
	timeout := time.Duration(0),
	allocator := context.allocator,
) -> (
	output_json: string,
	err: Error,
) {
	text, e := json.marshal(input, JSON_OPTIONS, context.temp_allocator)
	if e != nil {
		return "", failure(.Setup, "session %s's input can't be written as JSON: %v", session_id, e)
	}
	return supervisor.run(supervisor.data, agent, session_id, string(text), timeout, allocator)
}

// `supervise` for a typed output, which is in `allocator`: `T` is what `agent` returns, or anything its JSON fits.
supervise_as :: proc(
	$T: typeid,
	supervisor: Supervisor,
	agent: Supervised_Agent,
	session_id: string,
	input: any,
	timeout := time.Duration(0),
	allocator := context.allocator,
) -> (
	output: T,
	err: Error,
) {
	text := supervise(supervisor, agent, session_id, input, timeout, context.temp_allocator) or_return
	if e := json.unmarshal_string(text, &output, allocator = allocator); e != nil {
		return {}, failure(.Setup, "session %s's output is no %v: %v", session_id, typeid_of(T), e)
	}
	return output, nil
}

// ---------- Failures for a supervisor of your own to return ----------

// The failure of a session given up on after `attempts`, the last of which failed with `cause`.
session_failed :: proc(session_id: string, attempts: int, cause: Failure) -> Failure {
	f := failure(
		.Session_Failed,
		"Supervised session %s failed after %d attempts: %s",
		session_id,
		attempts,
		cause.message,
	)
	f.attempts = attempts
	f.cause = cause.cause if cause.kind == .Session_Failed else cause.kind
	return f
}

// The failure of running a session as `asked` that was started as another agent, `owner`.
wrong_agent :: proc(session_id, owner, asked: string) -> Failure {
	return failure(.Setup, "session %s belongs to agent %s, not %s", session_id, owner, asked)
}

// The failure of a caller whose timeout ran out.
timed_out :: proc(session_id: string) -> Failure {
	return failure(.Timed_Out, "session %s is still running", session_id)
}

DEFAULT_MAX_ATTEMPTS :: 3

// ---------- In this process ----------

// Supervises sessions in this process, each on a thread of its own, its attempts one after another. The zero value is
// ready to use, and must not be moved: `local_supervisor` makes the `Supervisor` of it.
//
// A completed session's output stays in memory. One it gave up on can be run again, and its programs resume from their
// journals. Attempts have no epoch, since they never overlap, so another supervisor, in a later life of the program, can
// resume a session from a shared journal.
Local_Supervisor :: struct {
	// Per call that starts a session; 0 is 3.
	max_attempts: int,
	// Whether a failed attempt is worth another; nil is `retryable`.
	retry:        proc(err: Error) -> bool,

	mutex:        sync.Mutex,
	changed:      sync.Cond,
	allocator:    mem.Allocator,
	sessions:     map[string]^Local_Session,
	stop:         Stop,
}

@(private)
Local_Session :: struct {
	supervisor:   ^Local_Supervisor,
	id:           string,
	agent:        Supervised_Agent,
	input_json:   string,
	number:       int,
	thread:       ^thread.Thread,
	// Each start of the session is a round. `failure`, in the supervisor's allocator, is that of `failed_round`, the latest that failed.
	round:        int,
	failed_round: int,
	failure:      Error,
	output_json:  Maybe(string),
}

local_supervisor :: proc(s: ^Local_Supervisor) -> Supervisor {
	return {s, run_locally}
}

// Tells running sessions to stop, waits for them, and frees everything.
destroy_local_supervisor :: proc(s: ^Local_Supervisor) {
	stop(&s.stop)
	for _, session in s.sessions {
		thread.destroy(session.thread)
		delete(session.id, s.allocator)
		delete(session.agent.name, s.allocator)
		delete(session.input_json, s.allocator)
		destroy_error(session.failure, s.allocator)
		if output, completed := session.output_json.?; completed {
			delete(output, s.allocator)
		}
		free(session, s.allocator)
	}
	delete(s.sessions)
	s^ = {}
}

@(private)
run_locally :: proc(
	data: rawptr,
	agent: Supervised_Agent,
	session_id, input_json: string,
	timeout: time.Duration,
	allocator: mem.Allocator,
) -> (
	output_json: string,
	err: Error,
) {
	s := (^Local_Supervisor)(data)
	started := time.tick_now()
	sync.mutex_guard(&s.mutex)
	if s.allocator.procedure == nil {
		s.allocator = context.allocator
		s.sessions.allocator = s.allocator
	}
	session, known := s.sessions[session_id]
	if known && session.agent.name != agent.name {
		return "", wrong_agent(session_id, session.agent.name, agent.name)
	}
	if !known {
		session = new(Local_Session, s.allocator)
		session.supervisor = s
		session.id = strings.clone(session_id, s.allocator)
		session.agent = agent
		session.agent.name = strings.clone(agent.name, s.allocator)
		s.sessions[session.id] = session
	}
	if session.output_json == nil && session.round == session.failed_round {
		start_session(session, agent, input_json)
	}

	round := session.round
	for {
		if output, completed := session.output_json.?; completed {
			return strings.clone(output, allocator), nil
		}
		if session.failed_round >= round {
			return "", clone_error(session.failure, context.temp_allocator)
		}
		if timeout == 0 {
			sync.cond_wait(&s.changed, &s.mutex)
			continue
		}
		left := timeout - time.tick_since(started)
		if left <= 0 || !sync.cond_wait_with_timeout(&s.changed, &s.mutex, left) {
			if session.output_json == nil && session.failed_round < round {
				return "", timed_out(session_id)
			}
		}
	}
}

@(private)
start_session :: proc(session: ^Local_Session, agent: Supervised_Agent, input_json: string) {
	s := session.supervisor
	if session.thread != nil {
		// It has given up, and only has to return.
		thread.destroy(session.thread)
	}
	delete(session.input_json, s.allocator)
	session.input_json = strings.clone(input_json, s.allocator)
	session.agent.data = agent.data
	session.agent.run = agent.run
	session.round += 1
	session.thread = internal.start_thread(session, run_attempts, context, s.allocator)
	if session.thread == nil {
		fail_round(session, failure(.Died, "no thread could be started for session %s", session.id))
	}
}

@(private)
fail_round :: proc(session: ^Local_Session, err: Error) {
	destroy_error(session.failure, session.supervisor.allocator)
	session.failure = clone_error(err, session.supervisor.allocator)
	session.failed_round = session.round
}

@(private)
run_attempts :: proc(session: ^Local_Session) {
	s := session.supervisor
	most := s.max_attempts if s.max_attempts > 0 else DEFAULT_MAX_ATTEMPTS
	retry := s.retry if s.retry != nil else retryable
	for try := 1; ; try += 1 {
		session.number += 1
		attempt := Attempt {
			session_id = session.id,
			number     = session.number,
			stop       = &s.stop,
		}
		output, err := session.agent.run(session.agent.data, session.input_json, attempt)

		if cause, failed := err.(Failure); failed {
			if try < most && !stopping(&s.stop) && retry(err) {
				free_all(context.temp_allocator)
				continue
			}
			sync.mutex_guard(&s.mutex)
			fail_round(session, session_failed(session.id, try, cause))
		} else {
			sync.mutex_guard(&s.mutex)
			session.output_json = strings.clone(output, s.allocator)
		}
		sync.cond_broadcast(&s.changed)
		return
	}
}

