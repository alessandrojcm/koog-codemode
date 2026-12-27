package codemode

import "core:encoding/json"
import "core:fmt"
import "core:mem"
import "core:strings"
import "core:sync"

// Where a tool with side effects records each call's result by its key, so that a call made again gets the first one's
// result instead of applying the effect again: see `once`. A deployment whose sessions move between machines needs a
// store all of them share.
Idempotency_Store :: struct {
	data:          rawptr,
	// The result recorded for `key`, or nil.
	get:           proc(data: rawptr, key: string, allocator: mem.Allocator) -> (Maybe(string), Error),
	// Records `result_json` for `key` unless it has a result, and returns the one it has then.
	put_if_absent: proc(data: rawptr, key, result_json: string, allocator: mem.Allocator) -> (string, Error),
}

// The result recorded for `key`, or else `effect`'s, recorded:
//
//	charge :: proc(invoice: Invoice, call: codemode.Program_Call) -> (Receipt, codemode.Tool_Error) {
//		return codemode.once(store, call.key, invoice, apply_charge)
//	}
//
// Applying an effect and recording it are two steps: a crash between them applies it again on recovery. Closing that
// window needs both in one transaction, which only the tool's own storage can give.
//
// An `effect` that fails records nothing and runs again on recovery, so fail only when no effect took place. The result
// is in the temporary allocator.
once :: proc(
	store: Idempotency_Store,
	key: string,
	args: $A,
	effect: proc(args: A) -> ($R, Tool_Error),
) -> (
	result: R,
	err: Tool_Error,
) {
	recorded, get_err := store.get(store.data, key, context.temp_allocator)
	if f, failed := get_err.(Failure); failed {
		return {}, f
	}
	text, done := recorded.?
	if !done {
		first := effect(args) or_return
		first_json := result_json_of(first) or_return
		kept, put_err := store.put_if_absent(store.data, key, first_json, context.temp_allocator)
		if f, failed := put_err.(Failure); failed {
			return {}, f
		}
		text = kept
	}
	// The first time too, so that every attempt sees the same.
	err = read_recorded(key, text, &result)
	return
}

@(private)
read_recorded :: proc(key, text: string, result: any) -> Tool_Error {
	if e := json.unmarshal_any(transmute([]byte)text, result, allocator = context.temp_allocator); e != nil {
		return fmt.tprintf("the result recorded for %s can't be read: %v", key, e)
	}
	return nil
}

memory_idempotency_store :: proc(s: ^Memory_Store) -> Idempotency_Store {
	return {
		data = s,
		get = proc(data: rawptr, key: string, allocator: mem.Allocator) -> (Maybe(string), Error) {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			if json, ok := s.results[key]; ok {
				return strings.clone(json, allocator), nil
			}
			return nil, nil
		},
		put_if_absent = proc(data: rawptr, key, result_json: string, allocator: mem.Allocator) -> (string, Error) {
			s := memory_lock(data)
			defer sync.mutex_unlock(&s.mutex)
			if key not_in s.results {
				s.results[strings.clone(key, s.allocator)] = strings.clone(result_json, s.allocator)
			}
			return strings.clone(s.results[key], allocator), nil
		},
	}
}
