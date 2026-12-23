# Two BEAM nodes, each an OS process of its own, sharing nothing but PostgreSQL. A runs an agent session and is killed
# (or cut off) in the middle of its program; B finishes it. This script starts them and watches, and isn't part of
# their cluster. `mise run elixir:demo kill` or `split`.
{:module, _, node_module, _} =
  defmodule Demo.Node do
    @moduledoc "What runs on each node: the database, the supervisor and the agent."
    alias Codemode.Agent, as: CodeAgent
    alias Codemode.Agent.PostgresCheckpointStore
    alias Codemode.{Durable, Tool}
    alias Codemode.Durable.{Postgres, PostgresJournalStore, PostgresSnapshotStore}
    alias Codemode.Supervision.{Cluster, SupervisedAgent}
    alias Codemode.Testing.ScriptedLLM

    @prefix "demo_"
    @database [hostname: "127.0.0.1", port: 55_433, username: "codemode", password: "codemode", database: "codemode"]

    @program """
    let total = 0;
    for (const invoice of inputs.invoices) total += (await tools.charge({ invoice })).amount;
    const receipts = await Promise.all([1, 2].map(invoice => tools.receipt({ invoice })));
    return { total, receipts };
    """

    def start do
      children = [
        {Postgrex, [name: Demo.DB] ++ @database},
        {Cluster, name: Demo.Sessions, conn: Demo.DB, prefix: @prefix, agents: [billing()]}
      ]

      {:ok, supervisor} = Supervisor.start_link(children, strategy: :rest_for_one)
      # The process that calls this from outside ends right after.
      Process.unlink(supervisor)
      :ok
    end

    # An application's migrations would do this, before it starts its supervisor.
    def create_tables do
      {:ok, conn} = Postgrex.start_link(@database)
      Postgres.create!(conn, @prefix)

      for sql <- [
            "CREATE TABLE IF NOT EXISTS demo_session_attempts (id BIGSERIAL, session TEXT, invoice BIGINT, node TEXT)",
            "CREATE TABLE IF NOT EXISTS demo_session_charges (call_key TEXT PRIMARY KEY, session TEXT, invoice BIGINT)"
          ],
          do: Postgrex.query!(conn, sql, [])

      GenServer.stop(conn)
    end

    def run_session(id, timeout), do: Cluster.run(Demo.Sessions, billing(), id, [1, 2, 3, 4, 5, 6], timeout)

    def query!(sql, args \\ []), do: Postgrex.query!(Demo.DB, sql, args).rows

    # The LLM is scripted; everything else is what a real agent has.
    defp billing do
      invoices = Codemode.Input.new("invoices", {:list, :integer}, "The invoices to charge.", & &1)

      agent =
        CodeAgent.new(Codemode.new([charge(), receipt()], inputs: [invoices]),
          chat: ScriptedLLM.chat([{:program, @program}]),
          output: {:object, total: :integer, receipts: {:list, :string}},
          durable:
            Durable.new(
              journal: PostgresJournalStore.new(Demo.DB, prefix: @prefix),
              snapshots: PostgresSnapshotStore.new(Demo.DB, prefix: @prefix),
              snapshot_every: 2
            ),
          checkpoints: PostgresCheckpointStore.new(Demo.DB, prefix: @prefix)
        )

      %SupervisedAgent{
        name: "billing",
        run: fn invoices, attempt ->
          {:ok, output} = CodeAgent.run(agent, invoices, attempt)
          output
        end
      }
    end

    # The effect comes first and the answer 300 ms later, so that A dies with a charge made and not journaled: the case
    # where only the tool can prevent a double charge, by its call key.
    defp charge do
      Tool.new("charge", "Charges an invoice.",
        params: [invoice: :integer],
        result: {:object, invoice: :integer, amount: :integer},
        run: fn %{"invoice" => invoice}, call ->
          session = call.run_id |> String.split(":") |> hd()

          query!("INSERT INTO demo_session_attempts (session, invoice, node) VALUES ($1, $2, $3)", [
            session,
            invoice,
            me()
          ])

          query!("INSERT INTO demo_session_charges VALUES ($1, $2, $3) ON CONFLICT DO NOTHING", [
            call.call_key,
            session,
            invoice
          ])

          Process.sleep(300)
          %{invoice: invoice, amount: invoice * 100}
        end
      )
    end

    defp receipt do
      Tool.new("receipt", "Writes an invoice's receipt.",
        params: [invoice: :integer],
        result: :string,
        run: fn %{"invoice" => invoice} -> "receipt ##{invoice} from #{me()}" end
      )
    end

    defp me, do: node() |> to_string() |> String.split("@") |> hd()
  end

defmodule Demo do
  @moduledoc "Starts the two nodes, breaks one, and checks what the other makes of it."

  def run(scenario, node_module) do
    b = start_node("b", node_module)
    a = start_node("a", node_module)
    true = :peer.call(a.peer, Node, :connect, [b.node])

    session = "billing-#{System.system_time(:millisecond)}"
    say("starting session #{session} on #{a.node}: charge six invoices, then write two receipts at once")
    # A caller of A's; its giving up, or dying with A, leaves the session running.
    :peer.cast(a.peer, Demo.Node, :run_session, [session, 60_000])

    wait_until(fn -> [[4]] == query(b, "SELECT count(*) FROM demo_session_attempts WHERE session = $1", [session]) end)
    [[journaled]] = query(b, "SELECT count(*) FROM demo_records WHERE run_id LIKE $1", ["#{session}:%"])
    [[1, owner]] = query(b, "SELECT attempt, node FROM demo_sessions WHERE session_id = $1", [session])
    say("#{owner} runs attempt 1; charge 4 is in flight, #{journaled} results are journaled")

    # Either node may have taken the session.
    {broken, other} = if owner == to_string(a.node), do: {a, b}, else: {b, a}
    break(scenario, broken, other)

    cut = System.monotonic_time(:millisecond)
    {:ok, output} = :peer.call(other.peer, Demo.Node, :run_session, [session, 60_000], 61_000)
    say("#{other.node} sees the session end #{System.monotonic_time(:millisecond) - cut} ms later: #{inspect(output)}")

    [[attempt, finisher]] = query(other, "SELECT attempt, node FROM demo_sessions WHERE session_id = $1", [session])
    [[epoch]] = query(other, "SELECT epoch FROM demo_runs WHERE run_id LIKE $1", ["#{session}:%"])
    say("finished by #{finisher} as attempt #{attempt}, the journal at epoch #{epoch}")

    attempts = query(other, "SELECT invoice, node FROM demo_session_attempts WHERE session = $1 ORDER BY id", [session])
    say("charge ran: " <> Enum.map_join(attempts, ", ", fn [invoice, node] -> "##{invoice} on #{node}" end))
    [[charges]] = query(other, "SELECT count(*) FROM demo_session_charges WHERE session = $1", [session])
    say("#{length(attempts)} attempts, #{charges} charges")

    %{"total" => 2100} = output
    6 = charges
    true = attempt >= 2 and epoch == attempt

    if scenario == "split", do: :peer.stop(broken.peer)
    :peer.stop(other.peer)
    say("ok")
  end

  defp break("kill", broken, _other) do
    say("kill -9 #{broken.os_pid} (#{broken.node})")
    {_, 0} = System.cmd("kill", ["-9", broken.os_pid])
  end

  defp break("split", broken, other) do
    say("disconnecting #{broken.node} from #{other.node}; both stay alive and reach the database")
    true = :peer.call(broken.peer, :erlang, :disconnect_node, [other.node])
  end

  defp start_node(name, node_module) do
    # The control connection is stdio, so this script stays out of the cluster and a split leaves it working.
    {:ok, peer, node} =
      :peer.start(%{
        name: String.to_charlist("codemode_#{name}"),
        host: ~c"127.0.0.1",
        longnames: true,
        connection: :standard_io,
        # Nodes reconnect only when told to, or the split would heal at once.
        args: [~c"-kernel", ~c"dist_auto_connect", ~c"never", ~c"-setcookie", ~c"codemode-demo"]
      })

    :ok = :peer.call(peer, :code, :add_paths, [:code.get_path()])
    {:module, _} = :peer.call(peer, :code, :load_binary, [Demo.Node, ~c"nodes.exs", node_module])
    for app <- [:postgrex, :telemetry], do: {:ok, _} = :peer.call(peer, Application, :ensure_all_started, [app])
    :ok = :peer.call(peer, Demo.Node, :create_tables, [])
    :ok = :peer.call(peer, Demo.Node, :start, [])
    os_pid = :peer.call(peer, System, :pid, [])
    say("#{node} is up, OS process #{os_pid}")
    %{peer: peer, node: node, os_pid: os_pid}
  end

  defp query(node, sql, args), do: :peer.call(node.peer, Demo.Node, :query!, [sql, args])

  defp wait_until(check) do
    unless check.() do
      Process.sleep(10)
      wait_until(check)
    end
  end

  defp say(line), do: IO.puts("==> #{line}")
end

Demo.run(hd(System.argv()), node_module)
