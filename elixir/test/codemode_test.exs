defmodule CodemodeTest do
  # Not async: it looks at the whole node's CPU time and native runs.
  use ExUnit.Case

  alias Codemode.Native

  test "a program calls tools and returns JSON" do
    tools = %{"add" => fn %{"a" => a, "b" => b} -> a + b end}
    code = "console.log('hi'); return { sum: await tools.add({ a, b: 3 }) }"
    assert {:ok, %{"sum" => 5}, ["hi"]} = Codemode.run(code, tools, bindings: %{a: 2})
  end

  test "Promise.all runs tools at the same time" do
    test = self()

    # Each call returns only once all 50 have started.
    tools = %{
      "meet" => fn %{"i" => i} ->
        send(test, {:here, self()})
        receive do: (:go -> i)
      end
    }

    gate = fn gate, pids ->
      if length(pids) == 50,
        do: Enum.each(pids, &send(&1, :go)),
        else: receive(do: ({:here, p} -> gate.(gate, [p | pids])))
    end

    run =
      Task.async(fn -> Codemode.run("return Promise.all([...Array(50).keys()].map(i => tools.meet({ i })))", tools) end)

    gate.(gate, [])
    assert {:ok, result, _} = Task.await(run)
    assert result == Enum.to_list(0..49)
  end

  test "a tool's failure is an Error the program can catch" do
    tools = %{"boom" => fn _ -> raise "no" end, "quit" => fn _ -> exit(:bye) end}

    code =
      "const f = async t => { try { await t({}) } catch (e) { return e.message } }; return [await f(tools.boom), await f(tools.quit)]"

    assert {:ok, ["no", "exit: :bye"], _} = Codemode.run(code, tools)
  end

  test "hostile programs fail without taking the node down" do
    assert {:error, {"SliceExceeded", _}, _} = Codemode.run("while (true) {}", %{}, limits: [slice_ms: 100])

    assert {:error, {"MemoryLimitExceeded", _}, _} =
             Codemode.run("const a = []; while (true) a.push('x'.repeat(1000) + a.length)", %{})

    assert {:error, _, _} = Codemode.run("const f = () => f() + 1; return f()", %{})
    assert {:error, _, _} = Codemode.run("let a = []; for (let i = 0; i < 1e6; i++) a = [a]; return a", %{})
    assert {:error, _, _} = Codemode.run("return (", %{})
  end

  test "programs compute off the schedulers" do
    arg = %{
      id: 1,
      code: "while (true) {}",
      run_id: "spin",
      bindings_json: nil,
      tool_names: [],
      limits: Native.limits(slice_ms: 1_000),
      determinism: nil,
      durable: nil
    }

    # The NIF returns while the program still has its second to go. Half the cores only: programs computing on all of
    # them crowd the schedulers' threads out (see the README).
    spinners = max(div(System.schedulers_online(), 2), 1)
    {us, _} = :timer.tc(fn -> for id <- 1..spinners, do: {:ok, _} = Native.start(%{arg | id: id}) end)
    assert us < 500_000
    assert Native.active_runs() == spinners
    for id <- 1..spinners, do: assert_receive({:codemode_done, ^id, %{error: {"SliceExceeded", _}}}, 5_000)
  end

  test "killing the process that started a run ends it, waiting or computing" do
    test = self()
    tools = %{"called" => fn _ -> send(test, :called) end, "wait" => fn _ -> Process.sleep(:infinity) end}
    tools = Map.update!(tools, "called", fn call -> fn args -> call.(args) && nil end end)
    assert eventually(fn -> Native.active_runs() == 0 end)

    for rest <- ["await tools.wait({})", "while (true) {}"] do
      owner = spawn(fn -> Codemode.run("await tools.called({}); #{rest}", tools, limits: [slice_ms: nil]) end)
      assert_receive :called, 1000
      Process.sleep(50)
      assert Native.active_runs() == 1
      Process.exit(owner, :kill)
      assert eventually(fn -> Native.active_runs() == 0 end)

      # psychoscript's worker thread has stopped computing too.
      :erlang.statistics(:runtime)
      Process.sleep(400)
      {_, cpu_ms} = :erlang.statistics(:runtime)
      assert cpu_ms < 200, "#{rest}: #{cpu_ms} ms of CPU in 400 ms"
    end
  end

  defp eventually(check, tries \\ 100) do
    cond do
      check.() -> true
      tries == 0 -> false
      true -> Process.sleep(20) && eventually(check, tries - 1)
    end
  end
end
