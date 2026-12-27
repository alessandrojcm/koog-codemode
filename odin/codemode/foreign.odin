#+private
package codemode

import "core:c"

// The C ABI of odin/native/codemode_c/src/lib.rs, whose `repr(C)` types these mirror field by field: change both together. An Odin
// `string` or `[]byte` is a pointer and a length, as `Bytes` is there.

when ODIN_OS == .Darwin {
	foreign import lib "../native/codemode_c/target/release/libcodemode_c.a"
} else when ODIN_OS == .Linux {
	foreign import lib {
		"../native/codemode_c/target/release/libcodemode_c.a",
		"system:gcc_s",
		"system:util",
		"system:rt",
		"system:pthread",
		"system:m",
		"system:dl",
	}
} else {
	#panic("koog-codemode's Odin bindings support macOS and Linux only")
}

Raw_Runtime :: struct {}

Raw_Limits :: struct {
	timeout_ms:     u64,
	clock:          u32,
	slice_ms:       u64,
	max_steps:      u64,
	max_heap_bytes: u64,
	max_tool_calls: u64,
}

Raw_Runtime_Options :: struct {
	tool_names:  []string,
	on_call:     proc "c" (data: rawptr, call: ^Raw_Call),
	data:        rawptr,
	limits:      Raw_Limits,
	determinism: ^Determinism,
}

Raw_Run :: struct {
	code:          string,
	run_id:        string,
	bindings_json: string,
}

Raw_Durability :: struct {
	journaled:        u64,
	snapshot_every:   u64,
	resume:           bool,
	resume_delivered: u64,
	resume_bytes:     []byte,
	on_snapshot:      proc "c" (data: rawptr, delivered: u64, bytes: ^[]byte),
	data:             rawptr,
}

// Only the fields the host reads: the library's allocation goes on after them.
Raw_Call :: struct {
	key:       string,
	name:      string,
	args_json: string,
}

// Only the fields the host reads: the library's allocation goes on after them.
Raw_Outcome :: struct {
	ok:                bool,
	value_json:        string,
	error_kind:        string,
	error_message:     string,
	logs:              []string,
	start:             u32,
	start_delivered:   u64,
	start_reason:      string,
	divergence:        u32,
	divergence_seq:    u64,
	snapshots_taken:   u64,
	snapshot_failures: []string,
}

@(default_calling_convention = "c", link_prefix = "kcm_")
foreign lib {
	runtime_new :: proc(options: ^Raw_Runtime_Options) -> ^Raw_Runtime ---
	runtime_free :: proc(runtime: ^Raw_Runtime) ---
	runtime_abort :: proc(runtime: ^Raw_Runtime) ---
	@(link_name = "kcm_execute")
	raw_execute :: proc(runtime: ^Raw_Runtime, run: ^Raw_Run) -> ^Raw_Outcome ---
	@(link_name = "kcm_execute_durable")
	raw_execute_durable :: proc(runtime: ^Raw_Runtime, run: ^Raw_Run, durability: ^Raw_Durability) -> ^Raw_Outcome ---
	outcome_free :: proc(outcome: ^Raw_Outcome) ---
	call_reply :: proc(call: ^Raw_Call, seq: ^u64, ok: c.bool, text: ^string) ---
	@(link_name = "kcm_snapshot_build")
	raw_snapshot_build :: proc(build: ^string) ---
}
