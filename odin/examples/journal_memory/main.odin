// Durable code mode in memory: an agent that bills five customers crashes in the fourth charge, after the customer was
// charged and before the program got the receipt, and `Local_Supervisor` runs it again. Nobody is charged twice.
//
// With `--tool-calling` the LLM calls `charge` itself, without code mode or a journal: the "before". The new attempt
// starts over, and charges four customers again.
package main

import "core:fmt"
import "core:os"
import "core:slice"
import "core:strings"
import "core:sync"

import "../../codemode"
import "../../contract"
import "../billing"

SESSION :: "invoices-2026-12"

// The payment provider, in this process. Like a real one's idempotency keys, it applies one charge per key and answers a
// key it has seen with the first charge. Receipts are numbered in the order charges are applied.
Ledger :: struct {
	mutex:      sync.Mutex,
	charges:    [dynamic]billing.Charge,
	// Without a journal, a call has no key that a retry would repeat.
	unkeyed:    bool,
	executions: int,
}

charge :: proc(invoice: billing.Invoice, call: codemode.Program_Call) -> (receipt: string, err: codemode.Tool_Error) {
	ledger := (^Ledger)(call.data)
	sync.mutex_guard(&ledger.mutex)
	ledger.executions += 1
	key := fmt.aprintf("unkeyed-%d", ledger.executions) if ledger.unkeyed else strings.clone(call.key)

	what := "already charged, same receipt"
	applied: billing.Charge
	for earlier in ledger.charges {
		if earlier.key == key {
			applied = earlier
		}
	}
	if applied.key == "" {
		what = "charged"
		applied = {
			receipt  = fmt.aprintf("rcpt-%d", len(ledger.charges) + 1),
			customer = strings.clone(invoice.customer),
			cents    = invoice.cents,
			key      = key,
		}
		append(&ledger.charges, applied)
	}
	fmt.printfln("  charge %s %d -> %s (%s; key %s)", invoice.customer, invoice.cents, applied.receipt, what, key)
	if ledger.executions == billing.CRASH_AT_CHARGE {
		fmt.printfln("  crash: %s is charged, and the program doesn't know", invoice.customer)
		return "", codemode.failure(.Died, "crashed after charging %s", invoice.customer)
	}
	return applied.receipt, nil
}

bill :: proc(agent: ^codemode.Agent, request: string, attempt: codemode.Attempt) -> (string, codemode.Error) {
	fmt.printfln("attempt %d", attempt.number)
	return codemode.run_agent(agent^, request, attempt, context.temp_allocator)
}

main :: proc() {
	tool_calling := slice.contains(os.args[1:], "--tool-calling")
	ledger := Ledger {
		unkeyed = tool_calling,
	}
	charge_tool := codemode.tool("charge", "Charges a customer and returns the receipt id.", charge, &ledger)

	// What must outlive an attempt. In this process's memory it survives a crashed attempt, not the process.
	store: codemode.Memory_Store
	agent := codemode.Agent {
		mode = {
			tools = {charge_tool},
			observer = {on_event = proc(_: codemode.Observer, event: codemode.Event) {
				if report, ok := event.(codemode.Run_Report); ok {
					billing.print_report(report)
				}
			}},
		},
		chat = billing.chat(),
		system = billing.SYSTEM,
		durable = codemode.Durable {
			journal = codemode.memory_journal_store(&store),
			snapshots = codemode.memory_snapshot_store(&store),
			snapshot_every = billing.SNAPSHOT_EVERY,
		},
		checkpoints = codemode.memory_checkpoint_store(&store),
	}

	calls: [len(billing.INVOICES)][1]codemode.Tool_Call
	script: [dynamic]contract.Step
	if tool_calling {
		for invoice, i in billing.INVOICES {
			arguments := fmt.aprintf(`{{"customer":"%s","cents":%d}}`, invoice.customer, invoice.cents)
			calls[i] = {{fmt.aprintf("call-%d", i + 1), "charge", arguments}}
			append(&script, calls[i][:])
		}
		append(&script, contract.Says("Charged 5 invoices."))
		steps := script[:]
		agent = {
			chat  = contract.scripted_chat(&steps),
			tools = {charge_tool},
		}
	}

	fmt.printfln("%s; session %s", "tool calling" if tool_calling else "durable code mode", SESSION)
	fmt.printfln("> %s", billing.REQUEST)
	supervisor: codemode.Local_Supervisor
	answer, err := codemode.supervise(
		codemode.local_supervisor(&supervisor),
		codemode.supervised("billing", &agent, bill),
		SESSION,
		string(billing.REQUEST),
	)
	if f, failed := err.(codemode.Failure); failed {
		fmt.eprintln(codemode.failure_message(&f))
		os.exit(1)
	}
	fmt.printfln("< %s", answer)
	fmt.printfln("ledger: %d charges for %d invoices", len(ledger.charges), len(billing.INVOICES))
	for invoice in billing.INVOICES {
		times := 0
		for c in ledger.charges {
			times += 1 if c.customer == invoice.customer else 0
		}
		if times != 1 {
			fmt.printfln("  %s was charged %d times", invoice.customer, times)
		}
	}
}
