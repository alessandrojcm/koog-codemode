# Durable code mode on PostgreSQL, across two OS processes. Node A starts a session and dies in its fourth charge, after
# charging the customer and before the program gets the receipt. Node B, started afterwards with the same session id,
# recovers the session from what A left in the database. Nothing notices A's death here: you start B. In demo/nodes.exs a
# cluster does that.
defmodule JournalPostgres do
  @moduledoc false
  alias Codemode.Session.PostgresCheckpointStore
  alias Codemode.Durable.{Postgres, PostgresJournalStore, PostgresSnapshotStore, Runs}
  alias Codemode.Examples.Billing
  alias Codemode.Supervision.Local

  @database [hostname: "127.0.0.1", port: 55_433, username: "codemode", password: "codemode", database: "codemode"]

  # What a process killed with SIGKILL reports.
  @died 137

  def run([node]), do: run([node, ""])
  def run([node, ""]), do: run([node, "invoices-2026-12"])

  def run([node, session]) when node in ["A", "B"] do
    {:ok, db} = Postgrex.start_link(@database)
    Postgres.create!(db)
    create_ledger(db)
    {:ok, sessions} = Local.start_link()
    executions = :counters.new(1, [])

    snapshots = PostgresSnapshotStore.new(db)

    charge =
      Billing.charge_tool(&charge(%{db: db, node: node, executions: executions, snapshots: snapshots}, &1, &2, &3))

    agent = Billing.agent(charge, PostgresJournalStore.new(db), snapshots, PostgresCheckpointStore.new(db))

    Billing.print_reports()
    IO.puts("Node #{node}, session #{session}")
    print_journals(agent.durable, session)
    {:ok, answer} = Local.run(sessions, Billing.supervised(agent), session, Billing.request())
    IO.puts("< #{answer}")
    print_ledger(db, session)
  end

  def run(_args) do
    IO.puts(:stderr, "usage: journal_postgres.exs <A|B> [session]")
    System.halt(2)
  end

  # The payment provider, as a table, so that it outlives the node that dies.
  defp create_ledger(db) do
    sql = """
    CREATE TABLE IF NOT EXISTS example_charges (
      receipt BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
      idempotency_key TEXT NOT NULL UNIQUE,
      customer TEXT NOT NULL,
      cents BIGINT NOT NULL,
      charged_by TEXT NOT NULL
    )
    """

    Postgrex.query!(db, sql, [])
  end

  defp charge(node, customer, cents, call) do
    {receipt, what} = apply_once(node, customer, cents, call.call_key)
    IO.puts("  charge #{customer} #{cents} -> #{receipt} (#{what}; key #{call.call_key})")
    :counters.add(node.executions, 1, 1)
    if node.node == "A" and :counters.get(node.executions, 1) == Billing.crash_at_charge(), do: die(node, call, receipt)
    receipt
  end

  defp apply_once(node, customer, cents, key) do
    insert = """
    INSERT INTO example_charges (idempotency_key, customer, cents, charged_by) VALUES ($1, $2, $3, $4)
    ON CONFLICT (idempotency_key) DO NOTHING RETURNING receipt
    """

    case Postgrex.query!(node.db, insert, [key, customer, cents, node.node]).rows do
      [[receipt]] ->
        {"rcpt-#{receipt}", "charged"}

      [] ->
        find = "SELECT receipt, charged_by FROM example_charges WHERE idempotency_key = $1"
        [[receipt, charged_by]] = Postgrex.query!(node.db, find, [key]).rows
        {"rcpt-#{receipt}", "already charged by node #{charged_by}, same receipt"}
    end
  end

  defp die(node, call, receipt) do
    Billing.await_snapshot(node.snapshots, call.run_id)
    IO.puts("  node A dies (exit #{@died}) before the program gets #{receipt}")
    System.halt(@died)
  end

  defp print_journals(durable, session) do
    {:ok, journals} = Runs.list(durable, session)
    if journals == [], do: IO.puts("  no journal")

    for journal <- journals do
      state = if journal.result_json, do: "finished", else: "unfinished"

      IO.puts(
        "  journal of #{journal.header.run_id}: epoch #{journal.epoch}, #{length(journal.calls)} records, #{state}"
      )
    end
  end

  defp print_ledger(db, session) do
    sql = """
    SELECT receipt, customer, cents, charged_by FROM example_charges WHERE starts_with(idempotency_key, $1)
    ORDER BY receipt
    """

    IO.puts("Ledger:")

    for [receipt, customer, cents, node] <- Postgrex.query!(db, sql, [Runs.run_id_prefix(session)]).rows do
      IO.puts("  rcpt-#{receipt}: #{customer} #{cents}, charged by node #{node}")
    end
  end
end

JournalPostgres.run(System.argv())
