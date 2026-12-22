# Two BEAM nodes, each an OS process of its own, sharing nothing but PostgreSQL. A owns a run and is killed (or cut
# off) mid-program; B finishes it. This script starts them and watches, and isn't part of their cluster.
{:module, _, billing, _} =
  defmodule Demo.Billing do
    @behaviour Codemode.Durable

    @impl true
    def tools, do: ["charge", "receipt"]

    # The effect comes first and the answer 300 ms later, so that A dies with a charge made and not journaled: the case
    # where only the tool can prevent a double charge, by its call key.
    @impl true
    def call("charge", %{"invoice" => invoice}, ctx) do
      query!("INSERT INTO demo_attempts (run_id, invoice, node) VALUES ($1, $2, $3)", [ctx.run_id, invoice, me()])

      query!("INSERT INTO demo_charges VALUES ($1, $2, $3, $4) ON CONFLICT DO NOTHING", [
        ctx.call_key,
        ctx.run_id,
        invoice,
        me()
      ])

      Process.sleep(300)
      %{invoice: invoice, amount: invoice * 100}
    end

    def call("receipt", %{"invoice" => invoice}, _ctx), do: "receipt ##{invoice} from #{me()}"

    def query!(sql, args \\ []), do: Postgrex.query!(Codemode.Durable.DB, sql, args)
    defp me, do: to_string(node())
  end

defmodule Demo do
  @program """
  let total = 0;
  for (const invoice of [1, 2, 3, 4, 5, 6]) total += (await tools.charge({ invoice })).amount;
  const receipts = await Promise.all([1, 2].map(invoice => tools.receipt({ invoice })));
  return { total, receipts };
  """

  def run(scenario, beam) do
    b = start_node("b", beam)
    a = start_node("a", beam)
    true = :peer.call(a.peer, Node, :connect, [b.node])

    for sql <- [
          "DROP TABLE IF EXISTS demo_attempts, demo_charges",
          "CREATE TABLE demo_attempts (id BIGSERIAL, run_id TEXT, invoice BIGINT, node TEXT)",
          "CREATE TABLE demo_charges (call_key TEXT PRIMARY KEY, run_id TEXT, invoice BIGINT, node TEXT)"
        ],
        do: query(b, sql)

    run_id = "billing-#{System.system_time(:second)}"
    say("starting #{run_id} on #{a.node}: charge six invoices, then two receipts at once")
    :ok = :peer.call(a.peer, Codemode.Durable, :start, [run_id, @program, Demo.Billing, [snapshot_every: 2]])

    wait_until(fn -> [[4]] == query(b, "SELECT count(*) FROM demo_attempts WHERE run_id = $1", [run_id]) end)
    [[journaled]] = query(b, "SELECT count(*) FROM codemode_ex_records WHERE run_id = $1", [run_id])
    say("charge 4 is in flight, #{journaled} results are journaled")

    case scenario do
      "kill" ->
        say("kill -9 #{a.os_pid} (#{a.node})")
        {_, 0} = System.cmd("kill", ["-9", a.os_pid])

      "split" ->
        say("disconnecting #{a.node} from #{b.node}; both stay alive")
        true = :peer.call(a.peer, :erlang, :disconnect_node, [b.node])
    end

    cut = System.monotonic_time(:millisecond)
    result = :peer.call(b.peer, Codemode.Durable, :await, [run_id], 60_000)
    say("#{b.node} sees the run end #{System.monotonic_time(:millisecond) - cut} ms later: #{inspect(result)}")

    [[epoch, owner, from]] =
      query(b, "SELECT epoch, owner, started_from FROM codemode_ex_runs WHERE run_id = $1", [run_id])

    say("finished by #{owner} at epoch #{epoch}, started from #{from}")

    say("journal:")

    for [seq, tool, args, epoch, owner] <-
          query(
            b,
            "SELECT seq, tool, args_json, epoch, owner FROM codemode_ex_records WHERE run_id = $1 ORDER BY seq",
            [run_id]
          ),
        do: IO.puts("    #{seq}  #{String.pad_trailing(tool <> args, 24)} epoch #{epoch}  #{owner}")

    attempts = query(b, "SELECT invoice, node FROM demo_attempts WHERE run_id = $1 ORDER BY id", [run_id])
    say("charge ran: " <> Enum.map_join(attempts, ", ", fn [i, n] -> "##{i} on #{hd(String.split(n, "@"))}" end))
    [[charges]] = query(b, "SELECT count(*) FROM demo_charges WHERE run_id = $1", [run_id])
    say("#{length(attempts)} attempts, #{charges} charges")

    {:ok, %{"total" => 2100}} = result
    6 = charges

    [^owner] =
      query(b, "SELECT DISTINCT owner FROM codemode_ex_records WHERE run_id = $1 AND epoch = 2", [run_id])
      |> List.flatten()

    if scenario == "split", do: :peer.stop(a.peer)
    :peer.stop(b.peer)
    say("ok")
  end

  defp start_node(name, beam) do
    # The control connection is stdio, so this script stays out of the cluster and a split leaves it working.
    {:ok, peer, node} =
      :peer.start(%{
        name: String.to_atom("codemode_#{name}"),
        host: ~c"127.0.0.1",
        longnames: true,
        connection: :standard_io,
        # Nodes reconnect only when told to, or the split would heal at once.
        args: [~c"-kernel", ~c"dist_auto_connect", ~c"never", ~c"-setcookie", ~c"codemode-demo"]
      })

    :ok = :peer.call(peer, :code, :add_paths, [:code.get_path()])
    {:module, _} = :peer.call(peer, :code, :load_binary, [Demo.Billing, ~c"nodes.exs", beam])

    for {key, value} <- Application.get_all_env(:codemode),
        do: :peer.call(peer, Application, :put_env, [:codemode, key, value])

    {:ok, _} = :peer.call(peer, Application, :ensure_all_started, [:codemode])
    os_pid = :peer.call(peer, System, :pid, [])
    say("#{node} is up, OS process #{os_pid}")
    %{peer: peer, node: node, os_pid: os_pid}
  end

  defp query(node, sql, args \\ []), do: :peer.call(node.peer, Demo.Billing, :query!, [sql, args]).rows

  defp wait_until(check), do: check.() || (Process.sleep(10) && wait_until(check))

  defp say(line), do: IO.puts("==> #{line}")
end

Demo.run(hd(System.argv()), billing)
