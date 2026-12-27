defmodule Codemode.DurableTest do
  use ExUnit.Case, async: true

  import ExUnit.CaptureLog

  alias Codemode.{Durable, FencedOutError, Input, ProgramMismatchError, ReplayDivergedError, Result, SetupError, Tool}
  alias Codemode.Durable.{IdempotencyStore, InMemoryIdempotencyStore, InMemoryJournalStore, InMemorySnapshotStore}
  alias Codemode.Durable.{JournalStore, ProgramHash, Report, Runs, SnapshotStore}
  alias Codemode.Result.{Failure, Success}
  alias Codemode.Supervision.Attempt
  alias Codemode.Test.Tools

  @sum "let sum = 0; for (let i = 0; i < 6; i++) sum += await tools.step({ i }); return sum"

  defmodule Hooked do
    @moduledoc "A journal or snapshot store that calls a function first, which may answer for it."
    @behaviour JournalStore
    defstruct [:store, :hook]

    defp pass(%{store: %module{} = store, hook: hook}, name, args),
      do: hook.(name, args) || apply(module, name, [store | args])

    @impl JournalStore
    def claim(s, header, epoch), do: pass(s, :claim, [header, epoch])
    @impl JournalStore
    def record_call(s, id, epoch, call), do: pass(s, :record_call, [id, epoch, call])
    @impl JournalStore
    def complete(s, id, epoch, json), do: pass(s, :complete, [id, epoch, json])
    @impl JournalStore
    def read(s, id), do: pass(s, :read, [id])
    @impl JournalStore
    def list_run_ids(s, prefix), do: pass(s, :list_run_ids, [prefix])
    @impl JournalStore
    def delete(s, id), do: pass(s, :delete, [id])
    @impl JournalStore
    def delete_finished_before(s, prefix, ms), do: pass(s, :delete_finished_before, [prefix, ms])
    # And those of a snapshot store; the two share delete/2, so only one behaviour is declared.
    def put(s, snapshot), do: pass(s, :put, [snapshot])
    def latest(s, id, build), do: pass(s, :latest, [id, build])
  end

  setup context do
    journal = InMemoryJournalStore.new(start_supervised!(InMemoryJournalStore))
    snapshots = InMemorySnapshotStore.new(start_supervised!(InMemorySnapshotStore))
    test = self()
    handler = "#{inspect(context.test)}"

    :telemetry.attach(handler, [:codemode, :durable, :stop], &__MODULE__.forward_report/4, test)

    on_exit(fn -> :telemetry.detach(handler) end)
    session = "s#{System.unique_integer([:positive])}"
    %{durable: Durable.new(journal: journal), snapshots: snapshots, session: session, run_id: Runs.run_id(session, "c")}
  end

  def forward_report(_event, _measurements, metadata, test), do: send(test, {:report, metadata.report})

  # Each run is a process of its own, as an attempt is.
  defp start(context, code, opts \\ []) do
    {opts, more} = Keyword.split(opts, [:durable, :tools, :new, :attempt, :context])
    [] = more
    code_mode = Codemode.new(opts[:tools] || [Tools.step(self())], opts[:new] || [])

    run = [
      session_id: context.session,
      call_id: "c",
      durable: opts[:durable] || context.durable,
      attempt: opts[:attempt],
      context: opts[:context]
    ]

    test = self()

    {pid, _monitor} =
      spawn_monitor(fn ->
        outcome =
          case Codemode.run(code_mode, code, run) do
            {:ok, result} -> result
            {:error, error} -> error
          end

        send(test, {:ran, self(), outcome})
      end)

    # One a test leaves waiting for a step would run into its timeout.
    on_exit(fn -> Process.exit(pid, :kill) end)

    pid
  end

  defp await(pid) do
    assert_receive {:ran, ^pid, outcome}, 5_000
    outcome
  end

  defp report(context) do
    run_id = context.run_id
    assert_receive {:report, %Report{run_id: ^run_id} = report}, 1_000
    report
  end

  defp step(i) do
    assert_receive {:step, ^i, pid, call}, 2_000
    send(pid, :go)
    call.call_key
  end

  # Kills the run, with the call in flight, once `steps` results are journaled.
  defp crash_after(context, pid, steps) do
    for i <- steps, do: step(i)
    assert_receive {:step, _i, tool, call}, 2_000
    Process.exit(pid, :kill)
    assert_receive {:DOWN, _, _, ^pid, :killed}
    assert CodemodeTest.eventually(fn -> not Process.alive?(tool) end)
    {:ok, journal} = JournalStore.read(context.durable.journal, context.run_id)
    assert length(journal.calls) == Enum.count(steps)
    call.call_key
  end

  test "a run killed mid-program resumes without repeating the calls it journaled", context do
    key = crash_after(context, start(context, @sum), 0..3)
    again = start(context, @sum)
    # The call in flight, and only it, is made again, with its key.
    assert step(4) == key
    step(5)
    assert %Success{value: 150} = await(again)
    refute_received {:step, _, _, _}
    assert %Report{epoch: 2, replayed_calls: 4, live_calls: 2, unjournaled_calls: 0} = report = report(context)
    assert Report.recovered?(report)

    assert %Success{value: 150} = await(start(context, @sum))
    assert %Report{epoch: 3, returned_recorded_result: true, replayed_calls: 0} = report(context)
  end

  test "random numbers and the clock are the same after a crash", context do
    code =
      "const a = [Math.random(), crypto.randomUUID(), Date.now()]; await tools.step({ i: 0 }); await tools.step({ i: a[0] }); return a"

    pid = start(context, code)
    step(0)
    assert_receive {:step, random, _, _}, 2_000
    Process.exit(pid, :kill)
    again = start(context, code)
    step(random)
    assert %Success{value: [^random, _, _]} = await(again)
  end

  test "a race has the same winner after a crash, though the journal answers every call at once", context do
    code =
      "const first = await Promise.race([0, 1, 2].map(i => tools.step({ i }))); await tools.step({ i: 9 }); return first"

    pid = start(context, code)

    pids =
      for i <- 0..2 do
        assert_receive {:step, ^i, pid, _}, 2_000
        pid
      end

    for {pid, count} <- pids |> Enum.reverse() |> Enum.with_index(1) do
      send(pid, :go)

      assert CodemodeTest.eventually(fn ->
               {:ok, j} = JournalStore.read(context.durable.journal, context.run_id)
               length(j.calls) == count
             end)
    end

    assert_receive {:step, 9, _, _}, 2_000
    Process.exit(pid, :kill)
    again = start(context, code)
    step(9)
    assert %Success{value: 20} = await(again)
  end

  test "a replayed run counts its journaled calls toward max_tool_calls, and limits aren't in the hash", context do
    crash_after(context, start(context, @sum), 0..1)
    again = start(context, @sum, new: [limits: [max_tool_calls: 3]])
    step(2)
    assert %Failure{kind: "ToolCallLimitExceeded", calls: calls} = await(again)
    # Replayed and live alike.
    assert Enum.map(calls, & &1.result_json) == ["0", "10", "20"]
    assert %Failure{calls: ^calls} = await(start(context, @sum))
  end

  test "a call whose argument isn't an object is journaled as failed without running", context do
    code =
      "let m; try { await tools.step('a') } catch (e) { m = e.name + ': ' + e.message }; return [m, await tools.step({ i: 1 }), await tools.step({ i: 2 })]"

    pid = start(context, code)
    step(1)
    assert_receive {:step, 2, _, _}
    Process.exit(pid, :kill)
    {:ok, %{calls: [refused, _]}} = JournalStore.read(context.durable.journal, context.run_id)
    assert refused.result == {:error, "tools.step takes one object of named arguments"}
    again = start(context, code)
    step(2)
    assert %Success{value: ["TypeError: tools.step takes one object of named arguments", 10, 20]} = await(again)
  end

  test "an owner that was fenced out raises, its tools end, and the program sees nothing", context do
    code = "try { await tools.step({ i: 0 }) } catch { await tools.step({ i: 666 }) }"
    old = start(context, code, attempt: %Attempt{session_id: context.session, number: 1, epoch: 1})
    assert_receive {:step, 0, tool, _}, 2_000
    new = start(context, code, attempt: %Attempt{session_id: context.session, number: 2, epoch: 2})
    assert_receive {:step, 0, new_tool, _}, 2_000
    send(tool, :go)
    assert %FencedOutError{epoch: 1} = await(old)
    assert %Report{epoch: 1, failure: %FencedOutError{}, unjournaled_calls: 1} = report(context)
    refute_received {:step, 666, _, _}
    send(new_tool, :go)
    assert %Success{} = await(new)
    # A finished run has nobody to fence: its result goes to an epoch that is too low, too.
    assert %Success{} = await(start(context, code, attempt: %Attempt{session_id: context.session, number: 1, epoch: 1}))
  end

  test "a journal that can't be written ends the run, and the result isn't released", context do
    fail = fn
      :record_call, _ -> {:error, %RuntimeError{message: "disk full"}}
      _, _ -> nil
    end

    durable = %{context.durable | journal: %Hooked{store: context.durable.journal, hook: fail}}
    pid = start(context, "await tools.step({ i: 0 }); await tools.step({ i: 1 })", durable: durable)
    step(0)
    assert %RuntimeError{message: "disk full"} = await(pid)
    refute_received {:step, 1, _, _}
  end

  test "another program, other tools or other inputs under a journaled id are rejected without taking the run",
       context do
    input = Input.new("n", :integer, "", & &1)
    owner = start(context, @sum, new: [inputs: [input]], context: 1)
    step(0)
    assert_receive {:step, 1, tool, _}, 2_000

    assert %ProgramMismatchError{} = await(start(context, "return 1", new: [inputs: [input]], context: 1))
    assert %ProgramMismatchError{} = await(start(context, @sum, new: [inputs: [input]], context: 2))
    assert %ProgramMismatchError{} = await(start(context, @sum, tools: [], new: [inputs: [input]], context: 1))

    send(tool, :go)
    for i <- 2..5, do: step(i)
    assert %Success{} = await(owner)
    assert %Success{} = await(start(context, @sum, new: [inputs: [input]], context: 1))
  end

  test "a replay that makes another call than the journal's, or never makes it, fails instead of going on", context do
    code = "for (let i = 0; i < 3; i++) await tools.step({ i })"
    crash_after(context, start(context, code), 0..1)

    changed = fn change ->
      hook = fn
        :claim, [header, epoch] ->
          {:ok, journal} = JournalStore.claim(context.durable.journal, header, epoch)
          {:ok, update_in(journal.calls, change)}

        _, _ ->
          nil
      end

      %{context.durable | journal: %Hooked{store: context.durable.journal, hook: hook}}
    end

    other = changed.(fn [first | rest] -> [%{first | args_json: ~s({"i":7})} | rest] end)
    assert %ReplayDivergedError{call_index: 0} = error = await(start(context, code, durable: other))
    assert Exception.message(error) =~ ~s|the journal has step({"i":7}), the program called step({"i":0})|

    # The first result to deliver is of a call the program would only make later.
    stalled =
      changed.(fn [first, second] -> [%{second | delivery_index: 0, call_index: 5}, %{first | delivery_index: 1}] end)

    assert %ReplayDivergedError{call_index: 5} = error = await(start(context, code, durable: stalled))
    assert Exception.message(error) =~ "the replay stalled"
  end

  test "durable runs need ids", context do
    code_mode = Codemode.new([])
    assert {:error, %SetupError{}} = Codemode.run(code_mode, "1", durable: context.durable, session_id: "s")
    assert {:error, %SetupError{}} = Codemode.run(code_mode, "1", durable: context.durable, call_id: "c")
    assert_raise SetupError, fn -> Codemode.run!(code_mode, "1", durable: context.durable) end
    assert_raise ArgumentError, fn -> Durable.new([]) end
    assert_raise ArgumentError, fn -> Durable.new(journal: context.durable.journal, snapshot_every: 0) end
  end

  describe "snapshots" do
    setup context do
      %{durable: %{context.durable | snapshots: context.snapshots, snapshot_every: 2}}
    end

    defp wait_for_snapshot(context, delivered) do
      build = SnapshotStore.Snapshot.current_build()

      assert CodemodeTest.eventually(fn ->
               match?(
                 {:ok, %{delivered: d}} when d >= delivered,
                 SnapshotStore.latest(context.snapshots, context.run_id, build)
               )
             end)
    end

    defp crash_with_snapshot(context) do
      pid = start(context, @sum)
      for i <- 0..3, do: step(i)
      assert_receive {:step, 4, _, call}, 2_000
      wait_for_snapshot(context, 2)
      Process.exit(pid, :kill)
      assert_receive {:DOWN, _, _, ^pid, :killed}
      call.call_key
    end

    test "a recovery resumes from the latest one, and they go when the run ends", context do
      key = crash_with_snapshot(context)
      again = start(context, @sum)
      assert step(4) == key
      step(5)
      assert %Success{value: 150} = await(again)
      assert %Report{resumed_from_snapshot: resumed, replayed_calls: replayed, live_calls: 2} = report(context)
      # A snapshot is taken at the program's next step boundary, so it may cover more than two results.
      assert resumed >= 2 and resumed + replayed == 4

      assert {:ok, nil} =
               SnapshotStore.latest(context.snapshots, context.run_id, SnapshotStore.Snapshot.current_build())
    end

    test "a call in flight at a snapshot runs once", context do
      code = "const slow = tools.step({ i: 9 }); for (let i = 0; i < 4; i++) await tools.step({ i }); return await slow"
      pid = start(context, code)
      assert_receive {:step, 9, slow, _}, 2_000
      for i <- 0..3, do: step(i)
      wait_for_snapshot(context, 2)
      send(slow, :go)
      assert %Success{value: 90} = await(pid)
      refute_received {:step, _, _, _}
    end

    test "one that can't be used, or a store that fails, only means a full replay", context do
      build = SnapshotStore.Snapshot.current_build()
      snapshot = %SnapshotStore.Snapshot{run_id: context.run_id, build: build, delivered: 2, bytes: "junk"}

      answers = [
        {:ok, snapshot},
        {:ok, %{snapshot | delivered: 99}},
        {:ok, %{snapshot | build: "other"}},
        {:ok, %{snapshot | run_id: "other"}},
        {:error, %RuntimeError{message: "gone"}}
      ]

      for {answer, n} <- Enum.with_index(answers) do
        context = %{context | session: "#{context.session}-#{n}", run_id: Runs.run_id("#{context.session}-#{n}", "c")}
        answer = with {:ok, %{run_id: id} = s} when id != "other" <- answer, do: {:ok, %{s | run_id: context.run_id}}
        hook = fn name, _args -> if(name == :latest, do: answer, else: {:error, %RuntimeError{message: "gone"}}) end

        log =
          capture_log(fn ->
            broken = %{context.durable | snapshots: %Hooked{store: context.snapshots, hook: hook}}
            pid = start(context, @sum, durable: broken)
            for i <- 0..3, do: step(i)
            assert_receive {:step, 4, _, _}, 2_000
            Process.exit(pid, :kill)
            again = start(context, @sum, durable: broken)
            step(4)
            step(5)
            assert %Success{value: 150} = await(again)
            assert %Report{resumed_from_snapshot: nil, replayed_calls: 4} = report(context)
          end)

        assert log =~ "could not save a snapshot"
        assert log =~ "could not delete its snapshots"

        assert log =~
                 if(match?({:error, _}, answer),
                   do: "could not read its latest snapshot",
                   else: "replays its journal from the start"
                 )
      end
    end
  end

  describe "operating on runs" do
    test "they are listed by session, whatever its id holds", context do
      sessions = ["a", "a:b", "a\\", "a\\:b", "a:"]
      for session <- sessions, do: %Success{} = await(start(%{context | session: session}, "return 1"))

      for session <- sessions do
        assert {:ok, [journal]} = Runs.list(context.durable, session)
        assert journal.header.run_id == Runs.run_id(session, "c")
        assert journal.header.code_mode_tool == "run_code"
        assert %Success{value: 1} = Runs.result(journal)
        refute Runs.abandoned?(journal)
      end
    end

    test "an abandoned run fences out its owner, and its next execution gets the failure with its calls", context do
      owner = start(context, @sum)
      step(0)
      assert_receive {:step, 1, tool, _}, 2_000
      assert {:ok, true} = Runs.abandon(context.durable, context.run_id, "stuck")
      assert {:ok, false} = Runs.abandon(context.durable, context.run_id)
      send(tool, :go)
      assert %FencedOutError{} = await(owner)
      assert %Failure{kind: "Abandoned", message: "stuck", calls: [%{tool: "step"}]} = await(start(context, @sum))
      # Whatever number a supervisor's next attempt has.
      low = %Attempt{session_id: context.session, number: 2, epoch: 1}
      assert %Failure{kind: "Abandoned"} = await(start(context, @sum, attempt: low))
      assert {:error, %Codemode.JournalError{}} = Runs.abandon(context.durable, "missing")
    end

    test "an abandon that a delete overtakes leaves no run behind", context do
      %Success{} = await(start(context, "return 1"))
      {:ok, journal} = JournalStore.read(context.durable.journal, context.run_id)

      hook = fn
        # As read just before the run finished; it is deleted right after.
        :read, _ ->
          {:ok, true} = JournalStore.delete(context.durable.journal, context.run_id)
          {:ok, %{journal | result_json: nil}}

        _, _ ->
          nil
      end

      durable = %{context.durable | journal: %Hooked{store: context.durable.journal, hook: hook}}
      assert {:ok, false} = Runs.abandon(durable, context.run_id)
      assert {:ok, nil} = JournalStore.read(context.durable.journal, context.run_id)
    end

    test "a deleted run runs again from the start, under new call keys", context do
      durable = %{context.durable | snapshots: context.snapshots}
      pid = start(context, "return tools.step({ i: 1 })", durable: durable)
      key = step(1)
      await(pid)

      :ok =
        SnapshotStore.put(context.snapshots, %SnapshotStore.Snapshot{
          run_id: context.run_id,
          build: "b",
          delivered: 1,
          bytes: ""
        })

      assert {:ok, true} = Runs.delete(durable, context.run_id)
      assert {:ok, false} = Runs.delete(durable, context.run_id)
      assert {:ok, nil} = SnapshotStore.latest(context.snapshots, context.run_id, "b")
      again = start(context, "return tools.step({ i: 1 })")
      assert_receive {:step, 1, tool, call}, 2_000
      assert {:error, %Codemode.JournalError{}} = Runs.delete(durable, context.run_id)
      send(tool, :go)
      await(again)
      assert call.call_key != key
    end

    test "finished runs are deleted by age, of one session or all", context do
      for session <- ["x", "y"], do: await(start(%{context | session: session}, "return 1"))
      future = DateTime.add(DateTime.utc_now(), 60)
      assert {:ok, []} = Runs.delete_finished_before(context.durable, DateTime.add(future, -3600))
      assert {:ok, ["x:c"]} = Runs.delete_finished_before(context.durable, future, session_id: "x")
      assert {:ok, ["y:c"]} = Runs.delete_finished_before(context.durable, future)
    end
  end

  test "an effect behind an idempotency store happens once, and its result is the first", _context do
    store = InMemoryIdempotencyStore.new(start_supervised!(InMemoryIdempotencyStore))

    effect = fn ->
      send(self(), :effect)
      %{amount: 1}
    end

    assert IdempotencyStore.once(store, "k", effect) == {:ok, %{"amount" => 1}}
    assert IdempotencyStore.once(store, "k", fn -> flunk("again") end) == {:ok, %{"amount" => 1}}
    assert_received :effect
    assert_raise RuntimeError, fn -> IdempotencyStore.once(store, "k2", fn -> raise "no effect" end) end
    assert IdempotencyStore.once!(store, "k2", fn -> nil end) == nil
    assert InMemoryIdempotencyStore.size(store) == 2
    assert {:ok, nil} = InMemoryIdempotencyStore.get(store, "k3")
    assert InMemoryIdempotencyStore.put_if_absent(store, "k", "2") == {:ok, ~s({"amount":1})}
  end

  test "the program hash covers what a replay depends on, and no wording or order" do
    tool = fn name, params, opts ->
      Tool.new(name, opts[:about] || "", params: params, result: opts[:result] || :unknown, run: & &1)
    end

    add = tool.("add", [a: :number, b: :number], [])
    echo = tool.("echo", [s: {:string, optional: true}], [])
    point = &tool.("move", [to: {:object, &1}], [])
    hash = ProgramHash.compute("p", [add, echo], nil)

    same = [
      [echo, add],
      [tool.("add", [b: :number, a: {:number, description: "x"}], about: "Sums.", result: :number), echo]
    ]

    for tools <- same, do: assert(ProgramHash.compute("p", tools, nil) == hash)

    different = [
      {"p;", [add, echo], nil},
      {"p", [add], nil},
      {"p", [add, tool.("echo", [s: :string], [])], nil},
      {"p", [tool.("add", [a: :number, b: :integer], []), echo], nil},
      {"p", [add, echo], "{}"}
    ]

    for {code, tools, inputs} <- different, do: assert(ProgramHash.compute(code, tools, inputs) != hash)
    xy = ProgramHash.compute("p", [point.(x: :integer, y: :integer)], nil)
    assert ProgramHash.compute("p", [point.(y: :integer, x: :integer)], nil) == xy
    assert ProgramHash.compute("p", [point.(x: :integer, y: {:integer, optional: true})], nil) != xy
  end

  test "results compare and render the same from the journal", context do
    live = await(start(context, "console.log(1); return { b: 1, a: 2 }"))
    assert await(start(context, "console.log(1); return { b: 1, a: 2 }")) == live
    assert Result.render(live) == ~s({"b":1,"a":2}\n\nconsole output:\n1)
  end

  defmodule Unreachable do
    @moduledoc "An idempotency store whose database is away."
    @behaviour IdempotencyStore
    defstruct []

    @impl true
    def get(_store, _key), do: {:error, %RuntimeError{message: "away"}}
    @impl true
    def put_if_absent(_store, _key, _json), do: {:error, %RuntimeError{message: "away"}}
  end

  test "an effect isn't applied when its store can't be read" do
    effect = fn -> flunk("applied") end
    assert {:error, %RuntimeError{message: "away"}} = IdempotencyStore.once(%Unreachable{}, "k", effect)
    assert_raise RuntimeError, "away", fn -> IdempotencyStore.once!(%Unreachable{}, "k", effect) end
  end
end
