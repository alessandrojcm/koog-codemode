// What the billing examples share: five invoices, and an LLM that follows a script instead of answering over a network.
package billing

import "core:fmt"
import "core:strings"

import "../../codemode"
import "../../contract"

Invoice :: struct {
	customer: string `about:"The customer to charge."`,
	cents:    int `about:"The amount, in cents."`,
}

// A charge a ledger has applied, under the idempotency key it was applied with.
Charge :: struct {
	receipt, customer: string,
	cents:             int,
	key:               string,
	charged_by:        string,
}

@(rodata)
INVOICES := [?]Invoice{{"ada", 1200}, {"grace", 800}, {"alan", 1500}, {"edsger", 300}, {"barbara", 950}}

REQUEST :: "Charge these invoices (amounts in cents): ada 1200, grace 800, alan 1500, edsger 300, barbara 950"

SYSTEM ::
	"You bill customers. Do all of the work in a single program for the run_code tool: charge each invoice once, one " +
	"after another, and return the receipt ids. Then answer with the receipt ids."

PROGRAM :: `const invoices = [["ada", 1200], ["grace", 800], ["alan", 1500], ["edsger", 300], ["barbara", 950]]
const receipts = []
for (const [customer, cents] of invoices) {
  receipts.push(await tools.charge({ customer, cents }))
}
return receipts`

// The run id of the program is `<session>:call-1`.
CALL_ID :: "call-1"

// The charge the examples die in: the fourth, for edsger, once the customer is charged and before the program knows.
CRASH_AT_CHARGE :: 4

// Small, so that a five-call program takes a snapshot before it dies. The default is 32.
SNAPSHOT_EVERY :: 2

@(private)
script := []contract.Step{contract.Program(PROGRAM), answer}

@(private)
answer :: proc(request: codemode.Request) -> string {
	receipts, _ := strings.replace_all(contract.last_result(request), `"`, "", context.temp_allocator)
	receipts, _ = strings.replace_all(receipts, ",", ", ", context.temp_allocator)
	return fmt.tprintf("Charged 5 invoices: %s.", strings.trim(receipts, "[]"))
}

// The LLM: it writes `PROGRAM`, then answers with the receipts it returned.
chat :: proc() -> codemode.Chat {
	return contract.scripted_chat(&script)
}

print_report :: proc(report: codemode.Run_Report) {
	fmt.printf("  program run %s, epoch %d: ", report.run_id, report.epoch)
	if report.resumed_from_snapshot > 0 {
		fmt.printf("resumed from the snapshot after %d results; ", report.resumed_from_snapshot)
	}
	fmt.printf("replayed %d from the journal, ran %d live", report.replayed, report.live)
	if report.returned_recorded_result {
		fmt.print("; returned the recorded output")
	}
	if f, failed := report.err.(codemode.Failure); failed {
		fmt.printf("; stopped: %s", codemode.failure_message(&f))
	}
	fmt.println()
}
