package codemode

import "core:fmt"

// What stops a run or a session, other than its program failing: that is a `Result`, for the LLM to read. Nil is none,
// so `or_return` works.
Error :: union {
	Failure,
}

Failure :: struct {
	kind:   Failure_Kind,
	// `failure_message` reads it. Kept inline, so that a failure owns no memory and can cross threads; a longer message
	// is cut.
	text:   [496]byte,
	length: int,
	// Of a `.Session_Failed`: how many attempts the session had, and what the last one failed with.
	attempts: int,
	cause:    Failure_Kind,
}

Failure_Kind :: enum {
	// A store's own error, such as a lost connection.
	Store,
	// The LLM could not be asked, or never got to an answer.
	Chat,
	// An attempt died, or a tool ended its run as if it had.
	Died,
	// The caller stopped waiting; the session goes on.
	Timed_Out,
	// An operation that makes no sense for a journal's state.
	Journal,
	// Another owner has claimed the run, or it has finished: the caller lost it and must stop.
	Fenced_Out,
	// The run's journal was written for another program, other tools or other inputs.
	Program_Mismatch,
	// A replay differed from its journal: the program isn't deterministic, or its tools changed.
	Replay_Diverged,
	// Something is wired so that it can't work, or couldn't recover.
	Setup,
	// The supervisor gave up on the session.
	Session_Failed,
}

failure :: proc(kind: Failure_Kind, format: string, args: ..any) -> Failure {
	f := Failure {
		kind = kind,
	}
	f.length = len(fmt.bprintf(f.text[:], format, ..args))
	return f
}

// The message, for as long as `f` lives.
failure_message :: proc(f: ^Failure) -> string {
	return string(f.text[:f.length])
}

// The kind of `err`, if it is one.
kind_of :: proc(err: Error) -> (kind: Failure_Kind, failed: bool) {
	f := err.(Failure) or_return
	return f.kind, true
}

// Whether another attempt could go better: a fenced-out, mismatched or diverged run, or a wrong setup, would fail the
// same way again.
retryable :: proc(err: Error) -> bool {
	f := err.(Failure) or_else Failure{}
	#partial switch f.cause if f.kind == .Session_Failed else f.kind {
	case .Fenced_Out, .Program_Mismatch, .Replay_Diverged, .Setup:
		return false
	}
	return true
}
