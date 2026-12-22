defmodule Codemode.DurableTest do
  use ExUnit.Case, async: true

  import ExUnit.CaptureLog

  alias Codemode.Durable
  alias Codemode.Durable.{DB, Journal, Recovery}

  defmodule Tools do
    @behaviour Codemode.Durable

    @impl true
    def tools, do: ["step", "random"]

    # Tells the test it runs, and returns when told to.
    @impl true
    def call("step", %{"i" => i}, ctx) do
      send(:global.whereis_name({:test, ctx.run_id}), {:step, i, self(), ctx.call_key})
      receive do: (:go -> i * 10)
    end
  end

  @sum "let sum = 0; for (let i = 0; i < 6; i++) sum += await tools.step({ i }); return sum"

  setup do
    run_id = "test-#{System.system_time()}-#{System.unique_integer([:positive])}"
    :yes = :global.register_name({:test, run_id}, self())
    on_exit(fn -> Postgrex.query!(DB, "DELETE FROM codemode_ex_runs WHERE run_id = $1", [run_id]) end)
    %{run_id: run_id}
  end

  defp step(i) do
    assert_receive {:step, ^i, pid, key}, 2000
    send(pid, :go)
    key
  end

  # Killing the owner sooner is fine too: the run then resumes from the snapshot before.
  defp wait_for_snapshot(run_id, delivered) do
    case Journal.snapshot(run_id, Codemode.Native.snapshot_build()) do
      {^delivered, _} -> :ok
      _ -> Process.sleep(10) && wait_for_snapshot(run_id, delivered)
    end
  end

  test "runs to the end and remembers its output", %{run_id: run_id} do
    :ok = Durable.start(run_id, @sum, Tools)
    for i <- 0..5, do: step(i)
    assert {:ok, 150} = Durable.await(run_id)
    assert :ok = Durable.start(run_id, @sum, Tools)
    assert {:error, :program_mismatch} = Durable.start(run_id, "return 1", Tools)
    refute_receive {:step, _, _, _}, 100
  end

  for snapshot_every <- [nil, 2] do
    test "a killed process's run continues where it was, snapshots: #{inspect(snapshot_every)}", %{run_id: run_id} do
      :ok = Durable.start(run_id, @sum, Tools, snapshot_every: unquote(snapshot_every))
      for i <- 0..3, do: step(i)
      assert_receive {:step, 4, tool, key}, 2000
      if unquote(snapshot_every), do: wait_for_snapshot(run_id, 4)

      log =
        capture_log(fn ->
          Process.exit(Durable.whereis(run_id), :kill)
          # The call in flight, and only it, is made again, with its key.
          assert_receive {:step, 4, again, ^key}, 2000
          refute Process.alive?(tool)
          send(again, :go)
          step(5)
          assert {:ok, 150} = Durable.await(run_id)
        end)

      assert log =~ "epoch 2, 4 results journaled"
      refute_receive {:step, _, _, _}, 50
      %{rows: [[from]]} = Postgrex.query!(DB, "SELECT started_from FROM codemode_ex_runs WHERE run_id = $1", [run_id])
      assert from == if(unquote(snapshot_every), do: "{:snapshot, 4}", else: ":start")
    end
  end

  test "random numbers and the clock survive a crash", %{run_id: run_id} do
    code = "const a = [Math.random(), Date.now()]; await tools.step({ i: 0 }); await tools.step({ i: a[0] }); return a"
    :ok = Durable.start(run_id, code, Tools)
    step(0)
    assert_receive {:step, random, _, _}, 2000
    capture_log(fn -> Process.exit(Durable.whereis(run_id), :kill) && step(random) end)
    assert {:ok, [^random, _]} = Durable.await(run_id)
  end

  test "a race has the same winner after a crash", %{run_id: run_id} do
    code = """
    const first = await Promise.race([0, 1, 2].map(i => tools.step({ i })));
    await tools.step({ i: 9 });
    return first
    """

    :ok = Durable.start(run_id, code, Tools)

    pids =
      for i <- 0..2 do
        assert_receive {:step, ^i, pid, _}, 2000
        pid
      end

    # Call 2 wins; the others are answered after it, and replay could deliver them all at once.
    for pid <- Enum.reverse(pids) do
      send(pid, :go)
      Process.sleep(20)
    end

    assert_receive {:step, 9, _, _}, 2000
    capture_log(fn -> Process.exit(Durable.whereis(run_id), :kill) && step(9) end)
    assert {:ok, 20} = Durable.await(run_id)
  end

  test "an owner that lost its run is locked out and stops", %{run_id: run_id} do
    :ok = Durable.start(run_id, @sum, Tools)
    step(0)
    assert_receive {:step, 1, tool, _}, 2000
    owner = Durable.whereis(run_id)
    monitor = Process.monitor(owner)

    # What another node's takeover does to the row.
    sql = "UPDATE codemode_ex_runs SET epoch = epoch + 1, owner = 'other@node' WHERE run_id = $1"
    Postgrex.query!(DB, sql, [run_id])

    log =
      capture_log(fn ->
        send(tool, :go)
        assert_receive {:DOWN, ^monitor, _, _, {:shutdown, :fenced}}, 2000
      end)

    assert log =~ "epoch 1 was fenced out"
    refute_receive {:step, _, _, _}, 100
    assert :fenced = Journal.record(run_id, 1, 1, 1, "step", "{}", {:ok, "10"})

    # `other@node` isn't in the cluster, so this node adopts the run, once however many ask.
    capture_log(fn ->
      assert run_id in Recovery.sweep()
      step(1)
      for i <- 2..5, do: step(i)
      assert {:ok, 150} = Durable.await(run_id)
    end)
  end

  test "of several claims from one epoch, one wins", %{run_id: run_id} do
    :created = Journal.create(run_id, @sum, Tools, [])
    Postgrex.query!(DB, "UPDATE codemode_ex_runs SET owner = 'other@node' WHERE run_id = $1", [run_id])
    # As seen by nodes that aren't the owner; this node's own later claims would succeed.
    assert {:ok, %{epoch: 1}} = Journal.claim(run_id, 0)
    Postgrex.query!(DB, "UPDATE codemode_ex_runs SET owner = 'other@node' WHERE run_id = $1", [run_id])
    assert :not_claimed = Journal.claim(run_id, 0)
  end
end
