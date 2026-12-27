// Failover: an agent session across two processes that share nothing but PostgreSQL. One runs the session and is broken in
// the middle of its program, and the other finishes it, without anyone asking it to.
//
//	durable kill    kills the process that runs the session (SIGKILL)
//	durable pause   stops it for a while (SIGSTOP), as a machine that is cut off or swaps, and then lets it go on:
//	                the journal refuses what it still tries to write
//
// This program starts itself twice more as the nodes, breaks one, and checks what the other makes of it.
package main

import "core:fmt"
import "core:log"
import "core:os"
import "core:strings"
import "core:sys/posix"
import "core:time"

import "../../codemode"
import "../../contract"
import "../../postgres"

DEFAULT_CONNINFO :: "host=127.0.0.1 port=55434 user=codemode password=codemode dbname=codemode"

// Short, so that the demo is. A dead node's session waits this long.
LEASE :: 2 * time.Second

PROGRAM :: `let total = 0;
for (const invoice of inputs.invoices) total += (await tools.charge({ invoice })).amount;
const receipts = await Promise.all([1, 2].map(invoice => tools.receipt({ invoice })));
return { total, receipts };`

Bill :: struct {
	total:    int,
	receipts: []string,
}

Node :: struct {
	name:  string,
	db:    postgres.Database,
	agent: codemode.Agent,
}

Args :: struct {
	invoice: int,
}

Charged :: struct {
	invoice, amount: int,
}

// The effect comes first and the answer 300 ms later, so that the node dies with a charge made and not journaled: the
// case where only the tool can prevent a double charge, by its call key.
charge :: proc(args: Args, call: codemode.Program_Call) -> (charged: Charged, err: codemode.Tool_Error) {
	node := (^Node)(call.data)
	invoice := i64(args.invoice)
	session := call.run_id[:strings.index_byte(call.run_id, ':')]
	_, _, attempted := postgres.query(
		&node.db,
		"INSERT INTO example_attempts (session, invoice, node) VALUES ($1, $2, $3)",
		session,
		invoice,
		node.name,
	)
	_, _, applied := postgres.query(
		&node.db,
		"INSERT INTO example_payments VALUES ($1, $2, $3) ON CONFLICT DO NOTHING",
		call.key,
		session,
		invoice,
	)
	if f, failed := attempted.(codemode.Failure); failed {
		return {}, f
	}
	if f, failed := applied.(codemode.Failure); failed {
		return {}, f
	}
	time.sleep(300 * time.Millisecond)
	return {args.invoice, args.invoice * 100}, nil
}

receipt :: proc(args: Args, call: codemode.Program_Call) -> (string, codemode.Tool_Error) {
	return fmt.tprintf("receipt #%d from %s", args.invoice, (^Node)(call.data).name), nil
}

bill :: proc(node: ^Node, invoices: []int, attempt: codemode.Attempt) -> (Bill, codemode.Error) {
	say("%s runs attempt %d", node.name, attempt.number)
	output, err := codemode.run_agent_as(Bill, node.agent, invoices, attempt, context.temp_allocator)
	if f, failed := err.(codemode.Failure); failed {
		say("%s's attempt %d stopped: %s", node.name, attempt.number, codemode.failure_message(&f))
	}
	return output, err
}

agent_of :: proc(node: ^Node) -> codemode.Supervised_Agent {
	return codemode.supervised("billing", node, bill)
}

say :: proc(format: string, args: ..any) {
	fmt.printfln("==> %s", fmt.tprintf(format, ..args))
}

must :: proc(err: codemode.Error, loc := #caller_location) {
	if f, failed := err.(codemode.Failure); failed {
		fmt.eprintfln("%v: %s", loc, codemode.failure_message(&f))
		os.exit(1)
	}
}

check :: proc(ok: bool, what: string) {
	if !ok {
		fmt.eprintfln("FAILED: %s", what)
		os.exit(1)
	}
}

conninfo :: proc() -> string {
	set := os.get_env("CODEMODE_CONNINFO", context.allocator)
	return set if set != "" else DEFAULT_CONNINFO
}

// What each node runs, until it is killed: a process of an ordinary service.
run_node :: proc(name: string) {
	context.logger = log.create_console_logger(.Warning)
	node := Node {
		name = name,
		db = {conninfo = conninfo(), prefix = "example_"},
	}
	script := []contract.Step{contract.Program(PROGRAM)}
	node.agent = {
		mode = {
			tools = {
				codemode.tool("charge", "Charges an invoice.", charge, &node),
				codemode.tool("receipt", "Writes an invoice's receipt.", receipt, &node),
			},
			inputs = {codemode.input("invoices", "The invoices to charge.", proc(invoices: []int) -> []int {
					return invoices
				})},
		},
		// The LLM is scripted; everything else is what a real agent has.
		chat = contract.scripted_chat(&script),
		durable = codemode.Durable {
			journal = postgres.journal_store(&node.db),
			snapshots = postgres.snapshot_store(&node.db),
			snapshot_every = 2,
		},
		checkpoints = postgres.checkpoint_store(&node.db),
	}
	cluster := postgres.Cluster {
		db     = &node.db,
		agents = {agent_of(&node)},
		name   = name,
		lease  = LEASE,
		poll   = 100 * time.Millisecond,
	}
	postgres.start(&cluster)
	for {
		time.sleep(time.Hour)
	}
}

query :: proc(db: ^postgres.Database, sql: string, session: string) -> postgres.Rows {
	rows, _, err := postgres.query(db, sql, session)
	must(err)
	return rows
}

one :: proc(db: ^postgres.Database, sql, session: string) -> string {
	rows := query(db, sql, session)
	return (rows[0][0].? or_else "") if len(rows) > 0 else ""
}

start_node :: proc(name: string) -> os.Process {
	program, found := os.get_executable_path(context.allocator)
	check(found == nil, "the path of this program")
	process, err := os.process_start(
		{command = {program, "node", name}, stdout = os.stdout, stderr = os.stderr},
	)
	check(err == nil, "a node should start")
	say("%s is up, process %d", name, process.pid)
	return process
}

main :: proc() {
	scenario := os.args[1] if len(os.args) > 1 else "kill"
	if scenario == "node" {
		run_node(os.args[2])
		return
	}
	if scenario != "kill" && scenario != "pause" {
		fmt.eprintln("usage: durable [kill|pause]")
		os.exit(2)
	}

	db := postgres.Database {
		conninfo = conninfo(),
		prefix   = "example_",
	}
	must(postgres.create_tables(&db))
	for sql in ([]string {
			"CREATE TABLE IF NOT EXISTS example_attempts (id BIGSERIAL, session TEXT, invoice BIGINT, node TEXT)",
			"CREATE TABLE IF NOT EXISTS example_payments (call_key TEXT PRIMARY KEY, session TEXT, invoice BIGINT)",
		}) {
		_, _, err := postgres.query(&db, sql)
		must(err)
	}

	names := [2]string{"node-a", "node-b"}
	nodes := [2]os.Process{start_node(names[0]), start_node(names[1])}
	defer for node in nodes {
		_ = os.process_kill(node)
		_, _ = os.process_wait(node)
	}

	session := fmt.aprintf("billing-%d", time.time_to_unix_nano(time.now()) / 1_000_000)
	say("starting session %s: charge six invoices, then write two receipts at once", session)
	// This process only asks, so its cluster isn't started.
	asking := postgres.Cluster {
		db = &db,
	}
	supervisor := postgres.cluster_supervisor(&asking)
	nobody: Node
	billing := agent_of(&nobody)
	invoices := []int{1, 2, 3, 4, 5, 6}
	// Giving up on the answer leaves the session running.
	_, asked := codemode.supervise(supervisor, billing, session, invoices, time.Millisecond)
	kind, _ := codemode.kind_of(asked)
	check(kind == .Timed_Out, "the session should be running")

	for one(&db, "SELECT count(*) FROM example_attempts WHERE session = $1", session) != "4" {
		time.sleep(10 * time.Millisecond)
	}
	owner := one(&db, "SELECT node FROM example_sessions WHERE session_id = $1", session)
	recorded := "SELECT count(*) FROM example_records WHERE starts_with(run_id, $1 || ':')"
	say("charge 4 is in flight on %s, %s results are journaled", owner, one(&db, recorded, session))
	broken := nodes[0] if owner == names[0] else nodes[1]

	say("%s %s (process %d)", scenario, owner, broken.pid)
	signal: posix.Signal = .SIGKILL if scenario == "kill" else .SIGSTOP
	check(posix.kill(posix.pid_t(broken.pid), signal) == .OK, "the signal should be sent")
	cut := time.tick_now()

	output, err := codemode.supervise(supervisor, billing, session, invoices, time.Minute)
	must(err)
	say("the session ended %.1f s later: %s", time.duration_seconds(time.tick_since(cut)), output)

	if scenario == "pause" {
		say("%s goes on", owner)
		check(posix.kill(posix.pid_t(broken.pid), .SIGCONT) == .OK, "the signal should be sent")
		time.sleep(time.Second)
	}

	finisher := one(&db, "SELECT node FROM example_sessions WHERE session_id = $1", session)
	attempt := one(&db, "SELECT attempt FROM example_sessions WHERE session_id = $1", session)
	epoch := one(&db, "SELECT epoch FROM example_runs WHERE starts_with(run_id, $1 || ':')", session)
	say("finished by %s as attempt %s, the journal at epoch %s", finisher, attempt, epoch)
	b := strings.builder_make()
	attempts := query(&db, "SELECT invoice, node FROM example_attempts WHERE session = $1 ORDER BY id", session)
	for row, i in attempts {
		fmt.sbprintf(&b, "%s#%s on %s", ", " if i > 0 else "", row[0].?, row[1].?)
	}
	say("charge ran: %s", strings.to_string(b))
	payments := one(&db, "SELECT count(*) FROM example_payments WHERE session = $1", session)
	say("%d attempts to charge, %s charges", len(attempts), payments)

	check(strings.contains(output, `"total":2100`), "the total should be 2100")
	check(payments == "6", "each invoice should be charged once")
	check(finisher != owner && attempt == "2" && epoch == "2", "the other node should finish it as attempt 2")
	say("ok")
}
