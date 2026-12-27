package tests

import "core:testing"

import "../codemode"
import "../contract"

@(test)
memory_stores_keep_their_contracts :: proc(t: ^testing.T) {
	s: codemode.Memory_Store
	defer codemode.destroy_memory_store(&s)
	journal := codemode.memory_journal_store(&s)
	contract.journal_store_contract(t, journal, journal)
	contract.snapshot_store_contract(t, codemode.memory_snapshot_store(&s))
	contract.checkpoint_store_contract(t, codemode.memory_checkpoint_store(&s))
}

@(test)
the_local_supervisor_keeps_its_contract :: proc(t: ^testing.T) {
	s: codemode.Local_Supervisor
	defer codemode.destroy_local_supervisor(&s)
	contract.supervisor_contract(t, codemode.local_supervisor(&s))
}
