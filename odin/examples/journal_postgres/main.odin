// Durable code mode on PostgreSQL, across two processes. Node A starts a session and dies in its fourth charge, after
// charging the customer and before the program gets the receipt. Node B, started afterwards with the same session id,
// recovers the session from what A left in the database. Nothing notices A's death here: you start B. The `durable`
// example has a cluster do that.
package main

import "core:fmt"
import "core:os"
import "core:sync"
import "core:time"

import "../../codemode"
import "../../postgres"
import "../billing"

CONNINFO :: "host=127.0.0.1 port=55434 user=codemode password=codemode dbname=codemode"

// What a process killed with SIGKILL reports.
DIED :: 137

Node :: struct {
	name, session: string,
	db:            postgres.Database,
	agent:         codemode.Agent,
	charges:       int,
}

fail :: proc(err: codemode.Error) {
	if f, failed := err.(codemode.Failure); failed {
		fmt.eprintln(codemode.failure_message(&f))
		os.exit(1)
	}
}

// The payment provider, as a table, so that it outlives the node that dies.
create_ledger :: proc(db: ^postgres.Database) -> codemode.Error {
	_, _, err := postgres.query(
		db,
		`CREATE TABLE IF NOT EXISTS example_charges (
		  receipt BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
		  idempotency_key TEXT NOT NULL UNIQUE,
		  customer TEXT NOT NULL,
		  cents INTEGER NOT NULL,
		  charged_by TEXT NOT NULL
		)`,
	)
	return err
}

charge :: proc(invoice: billing.Invoice, call: codemode.Program_Call) -> (receipt: string, err: codemode.Tool_Error) {
	node := (^Node)(call.data)
	charged_by, applied, e := apply(node, invoice, call.key)
	if f, failed := e.(codemode.Failure); failed {
		// Nobody knows whether the customer was charged, so neither may the program: the run ends, and is recovered.
		return "", f
	}
	what := "charged"
	if charged_by != "" {
		what = fmt.tprintf("already charged by node %s, same receipt", charged_by)
	}
	fmt.printfln("  charge %s %d -> %s (%s; key %s)", invoice.customer, invoice.cents, applied, what, call.key)
	if sync.atomic_add(&node.charges, 1) + 1 == billing.CRASH_AT_CHARGE && node.name == "A" {
		die(node, call.run_id, applied)
	}
	return applied, nil
}

// Charges once per key. `charged_by` is who had already.
apply :: proc(
	node: ^Node,
	invoice: billing.Invoice,
	key: string,
) -> (
	charged_by, receipt: string,
	err: codemode.Error,
) {
	find :: "SELECT receipt, charged_by FROM example_charges WHERE idempotency_key = $1"
	insert :: `INSERT INTO example_charges (idempotency_key, customer, cents, charged_by) VALUES ($1, $2, $3, $4)
	ON CONFLICT (idempotency_key) DO NOTHING RETURNING receipt, ''`
	rows, _ := postgres.query(&node.db, find, key) or_return
	if len(rows) == 0 {
		rows, _ = postgres.query(&node.db, insert, key, invoice.customer, i64(invoice.cents), node.name) or_return
	}
	if len(rows) == 0 {
		// Someone else's insert came between.
		rows, _ = postgres.query(&node.db, find, key) or_return
	}
	return rows[0][1].? or_else "", fmt.tprintf("rcpt-%s", rows[0][0].? or_else ""), nil
}

// Snapshots are saved in the background, so node A waits for one, to show a recovery from it every time. A real crash
// doesn't wait: it may lose the latest snapshot, and the recovery then replays more of the journal, to the same end.
die :: proc(node: ^Node, run_id, receipt: string) -> ! {
	store := postgres.snapshot_store(&node.db)
	for _ in 0 ..< 200 {
		latest, _ := store.latest(store.data, run_id, codemode.snapshot_build(), context.temp_allocator)
		if snapshot, saved := latest.?; saved {
			fmt.printfln("  snapshot stored after %d results", snapshot.delivered)
			break
		}
		time.sleep(50 * time.Millisecond)
	}
	fmt.printfln("  node A dies (exit %d) before the program gets %s", DIED, receipt)
	os.exit(DIED)
}

bill :: proc(node: ^Node, request: string, attempt: codemode.Attempt) -> (string, codemode.Error) {
	return codemode.run_agent(node.agent, request, attempt, context.temp_allocator)
}

main :: proc() {
	if len(os.args) < 2 || (os.args[1] != "A" && os.args[1] != "B") {
		fmt.eprintln("usage: journal_postgres <A|B> [session] [conninfo]")
		os.exit(2)
	}
	node := Node {
		name = os.args[1],
		session = os.args[2] if len(os.args) > 2 && os.args[2] != "" else "invoices-2026-12",
		db = {conninfo = os.args[3] if len(os.args) > 3 else CONNINFO},
	}
	fail(postgres.create_tables(&node.db))
	fail(create_ledger(&node.db))

	node.agent = {
		mode = {
			tools = {codemode.tool("charge", "Charges a customer and returns the receipt id.", charge, &node)},
			observer = {on_event = proc(_: codemode.Observer, event: codemode.Event) {
				if report, ok := event.(codemode.Run_Report); ok {
					billing.print_report(report)
				}
			}},
		},
		chat = billing.chat(),
		system = billing.SYSTEM,
		durable = codemode.Durable {
			journal = postgres.journal_store(&node.db),
			snapshots = postgres.snapshot_store(&node.db),
			snapshot_every = billing.SNAPSHOT_EVERY,
		},
		checkpoints = postgres.checkpoint_store(&node.db),
	}

	fmt.printfln("Node %s, session %s", node.name, node.session)
	journals, err := codemode.list_runs(node.agent.durable.?, node.session)
	fail(err)
	if len(journals) == 0 {
		fmt.println("  no journal")
	}
	for j in journals {
		state := "finished" if j.result_json != nil else "unfinished"
		fmt.printfln("  journal of %s: epoch %d, %d records, %s", j.header.run_id, j.epoch, len(j.calls), state)
	}

	supervisor: codemode.Local_Supervisor
	answer, failed := codemode.supervise(
		codemode.local_supervisor(&supervisor),
		codemode.supervised("billing", &node, bill),
		node.session,
		string(billing.REQUEST),
	)
	fail(failed)
	fmt.printfln("< %s", answer)
	fmt.println("Ledger:")
	keys := codemode.make_run_id(node.session, billing.CALL_ID)
	rows, _, e := postgres.query(
		&node.db,
		`SELECT receipt, customer, cents, charged_by FROM example_charges WHERE starts_with(idempotency_key, $1)
		ORDER BY receipt`,
		keys,
	)
	fail(e)
	for row in rows {
		fmt.printfln("  rcpt-%s: %s %s, charged by node %s", row[0].?, row[1].?, row[2].?, row[3].?)
	}
}
