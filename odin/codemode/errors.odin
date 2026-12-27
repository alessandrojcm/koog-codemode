package codemode

import "core:fmt"
import "core:strings"

// What stops a run or a session, other than its program failing: that is a `Result`, for the LLM to read. Nil is none,
// so `or_return` works.
Error :: union {
	Failure,
}

Failure :: struct {
	kind:     Failure_Kind,
	// In the temporary allocator of the thread that got the failure: `clone_error` keeps it for longer, or for another
	// thread.
	message:  string,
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

// A failure with a formatted message.
failure :: proc(kind: Failure_Kind, format: string, args: ..any) -> Failure {
	return {kind = kind, message = fmt.tprintf(format, ..args)}
}

// `err` with its message in `allocator`. `destroy_error` frees it.
clone_error :: proc(err: Error, allocator := context.allocator) -> Error {
	f, failed := err.(Failure)
	if !failed {
		return nil
	}
	f.message = strings.clone(f.message, allocator)
	return f
}

// Frees an error that `clone_error` made, and no other.
destroy_error :: proc(err: Error, allocator := context.allocator) {
	if f, failed := err.(Failure); failed {
		delete(f.message, allocator)
	}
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
