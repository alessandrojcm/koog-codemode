defmodule Codemode.SessionTest do
  use ExUnit.Case, async: true

  alias Codemode.Session
  alias Codemode.Session.{ChatError, CheckpointStore, InMemoryCheckpointStore}
  alias Codemode.{Durable, FencedOutError, SetupError, Tool}
  alias Codemode.Durable.{InMemoryJournalStore, Runs}
  alias Codemode.Supervision.{Attempt, Local, SessionFailedError, SupervisedAgent}
  alias Codemode.Test.Tools
  alias Codemode.Testing.ScriptedLLM

  defp agent(script, opts \\ []),
    do:
      Session.new(
        Codemode.new(opts[:tools] || Tools.arithmetic()),
        [chat: ScriptedLLM.chat(script)] ++ Keyword.delete(opts, :tools)
      )

  defp last(request), do: List.last(request.messages)

  defp durable do
    checkpoints = InMemoryCheckpointStore.new(start_supervised!(InMemoryCheckpointStore))

    [
      durable: Durable.new(journal: InMemoryJournalStore.new(start_supervised!(InMemoryJournalStore))),
      checkpoints: checkpoints
    ]
  end

  test "the LLM sees only the code-mode tool, and reads its programs' results until it answers" do
    script = [
      fn request ->
        assert [%{name: "run_code"}] = request.tools

        assert [%{"role" => "system", "content" => "Calculate."}, %{"role" => "user", "content" => "1 + 2?"}] =
                 request.messages

        {:program, "throw 1"}
      end,
      fn request ->
        assert %{
                 "role" => "tool",
                 "tool_call_id" => "call-1",
                 "is_error" => true,
                 "content" => "ExecutionFailure: " <> _
               } = last(request)

        {:program, "return tools.plus({ a: 1, b: 2 })"}
      end,
      fn request -> "It is #{last(request)["content"]}." end
    ]

    assert {:ok, "It is 3."} = Session.run(agent(script, system: "Calculate."), "1 + 2?")
  end

  test "calls the LLM got wrong are answered, and direct tools run" do
    now = Tool.new("now", "The time.", run: fn _args, call -> call.call_key end)

    calls = [
      %{"id" => "a", "name" => "now", "arguments" => %{}},
      %{"id" => "b", "name" => "later", "arguments" => %{}},
      %{"id" => "c", "name" => "run_code", "arguments" => %{"program" => "1"}},
      %{"id" => "d", "name" => "now", "arguments" => %{"x" => 1}}
    ]

    script = [
      calls,
      fn request ->
        request.messages
        |> Enum.take(-4)
        |> Enum.map(&[&1["tool_call_id"], &1["is_error"], &1["content"]])
        |> JSON.encode!()
      end
    ]

    assert {:ok, json} = Session.run(%{agent(script) | tools: [now]}, "go", "s")

    assert [["a", false, ~s("s:a")], ["b", true, missing], ["c", true, wrong], ["d", true, mismatch]] =
             JSON.decode!(json)

    assert missing == "There is no tool later. The tools are run_code, now."
    assert wrong =~ "takes one argument, code"
    assert mismatch =~ ~s("x" is not an argument)
  end

  test "a typed agent ends with its program's value, reminding an LLM that answers in text" do
    script = [
      "It is 3.",
      fn request ->
        assert last(request)["content"] =~
                 "Do the task by calling run_code, not in text: the value its program returns is the task's result, of type `{ n: number }`."

        {:program, "return [3]"}
      end,
      {:program, "return { n: await tools.plus({ a: 1, b: 2 }) }"},
      fn _request -> flunk("asked again") end
    ]

    assert {:ok, %{"n" => 3}} = Session.run(agent(script, output: {:object, n: :number}), %{"a" => 1})
  end

  test "an LLM that fails, or never answers, is an error" do
    assert {:error, %RuntimeError{}} = Session.run(agent([]), "x")
    assert_raise RuntimeError, fn -> Session.run!(agent([]), "x") end

    looping = %{
      agent([])
      | chat: fn _ ->
          {:ok, %{"tool_calls" => [%{"id" => "a", "name" => "run_code", "arguments" => %{"code" => "1"}}]}}
        end,
        max_turns: 3
    }

    assert {:error, %ChatError{}} = Session.run(looping, "x")
  end

  test "a supervised session killed mid-program resumes from its checkpoint and replays its journal" do
    test = self()
    code = "let t = 0; for (let i = 0; i < 4; i++) t += await tools.step({ i }); return t"

    script = [
      fn _ ->
        send(test, :asked)
        {:program, code}
      end,
      fn request -> "Total " <> last(request)["content"] end
    ]

    agent = agent(script, [tools: [Tools.step(test)]] ++ durable())

    supervised = %SupervisedAgent{
      name: "sum",
      run: fn input, attempt ->
        send(test, {:attempt, self()})
        Session.run!(agent, input, attempt)
      end
    }

    supervisor = start_supervised!(Local)
    run = Task.async(fn -> Local.run(supervisor, supervised, "s", "Sum.") end)

    assert_receive {:attempt, first}

    for i <- 0..1 do
      assert_receive {:step, ^i, pid, _}, 2_000
      send(pid, :go)
    end

    assert_receive {:step, 2, _, %{call_key: key}}, 2_000
    Process.exit(first, :kill)
    assert_receive {:attempt, _second}
    assert_receive {:step, 2, pid, %{call_key: ^key}}, 2_000
    send(pid, :go)
    assert_receive {:step, 3, pid, _}, 2_000
    send(pid, :go)

    assert {:ok, "Total 60"} = Task.await(run)
    # The LLM was asked for the program once.
    assert_received :asked
    refute_received :asked
    assert {:ok, [_]} = Runs.list(agent.durable, "s")

    # Finished, it gives its output from the checkpoint.
    assert {:ok, "Total 60"} = Session.run(%{agent | chat: fn _ -> flunk("asked") end}, "Sum.", "s")
  end

  test "a typed session that died after its program finished ends with the recorded value" do
    options = durable()
    typed = agent([{:program, "return 3"}, fn _ -> raise "asked again" end], [output: :integer] ++ options)
    assert {:ok, 3} = Session.run(typed, "x", "s")
    assert {:ok, 3} = Session.run(typed, "x", "s")
  end

  test "an attempt that was taken over can't go on" do
    options = durable()
    store = options[:checkpoints]

    script = [
      fn _ ->
        {:ok, nil} = CheckpointStore.claim(store, "s", 2)
        {:program, "return 1"}
      end
    ]

    assert {:error, %FencedOutError{}} =
             Session.run(agent(script, options), "x", %Attempt{session_id: "s", number: 1, epoch: 1})
  end

  test "a durable agent that couldn't recover fails at once, without retries" do
    options = durable()
    assert_raise SetupError, fn -> agent([], durable: options[:durable]) end
    assert_raise SetupError, fn -> agent([], checkpoints: options[:checkpoints]) end

    call = %{"name" => "run_code", "arguments" => %{"code" => "return 1"}}
    repeated = Map.put(call, "id", "same")
    supervisor = start_supervised!(Local)

    for {id, script} <- [{"none", [[call]]}, {"repeated", [[repeated], [repeated]]}] do
      supervised = %SupervisedAgent{
        name: "a",
        run: fn input, attempt -> Session.run!(agent(script, options), input, attempt) end
      }

      assert {:error, %SessionFailedError{attempts: 1, cause: %SetupError{}}} =
               Local.run(supervisor, supervised, id, "x")
    end
  end
end
