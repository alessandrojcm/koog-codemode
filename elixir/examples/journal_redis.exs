# Durable code mode with stores of your own, in Redis: an agent spells a word with one call per letter, and dies in the
# third. The next attempt resumes the program from its snapshot in Redis, and the journal answers the rest.
#
# The attempt dies in this node, so the agent's checkpoints can stay in memory; across nodes they need a store every node
# can reach, as the journal does.
defmodule JournalRedis do
  @moduledoc false
  alias Codemode.Agent, as: CodeAgent
  alias Codemode.Agent.InMemoryCheckpointStore
  alias Codemode.Durable
  alias Codemode.Durable.{JournalStore, Runs}
  alias Codemode.Examples.{Billing, RedisJournalStore, RedisSnapshotStore}
  alias Codemode.Supervision.{Local, SupervisedAgent}
  alias Codemode.Testing.ScriptedLLM
  alias Codemode.Tool

  @program """
  const a = await tools.step({ name: "a" })
  const b = await tools.step({ name: "b" })
  const c = await tools.step({ name: "c" })
  const d = await tools.step({ name: "d" })
  return a + b + c + d
  """

  def run do
    url = System.get_env("REDIS_URL", "redis://127.0.0.1:16381")
    {:ok, redis} = Redix.start_link(url)
    {:ok, checkpoints} = InMemoryCheckpointStore.start_link()
    {:ok, sessions} = Local.start_link()
    # The attempt's process, and the calls made, latest first.
    {:ok, state} = Agent.start_link(fn -> %{attempt: nil, calls: []} end)

    journal = RedisJournalStore.new(redis, prefix: "codemode-demo:")
    snapshots = RedisSnapshotStore.new(redis, prefix: "codemode-demo:")

    agent =
      CodeAgent.new(Codemode.new([step(state, snapshots)]),
        chat: ScriptedLLM.chat([{:program, @program}, &answer/1]),
        # A snapshot after every result, so that this short program shows one being used.
        durable: Durable.new(journal: journal, snapshots: snapshots, snapshot_every: 1),
        checkpoints: InMemoryCheckpointStore.new(checkpoints)
      )

    speller = %SupervisedAgent{
      name: "speller",
      run: fn question, attempt ->
        pid = self()
        Agent.update(state, &%{&1 | attempt: pid})
        {:ok, answer} = CodeAgent.run(agent, question, attempt)
        answer
      end
    }

    session = "demo-#{System.system_time(:millisecond)}"
    IO.puts("Session #{session}, on Redis at #{url}")
    Billing.print_reports()
    {:ok, answer} = Local.run(sessions, speller, session, "Spell the word")
    IO.puts("Tool calls, across attempts: #{state |> Agent.get(& &1.calls) |> Enum.reverse() |> Enum.join(", ")}")
    IO.puts("Answer: #{answer}")

    run_id = Runs.run_id(session, "call-1")
    {:ok, stored} = JournalStore.read(journal, run_id)
    IO.puts("In Redis, #{run_id}: epoch #{stored.epoch}, output #{stored.result_json}")

    for call <- stored.calls do
      {:ok, json} = call.result
      IO.puts("  seq #{call.delivery_index}: call #{call.call_index} #{call.tool}(#{call.args_json}) = #{json}")
    end
  end

  defp step(state, snapshots) do
    Tool.new("step", "Returns its name.",
      params: [name: :string],
      result: :string,
      run: fn %{"name" => name}, call ->
        before = Agent.get_and_update(state, &{&1, %{&1 | calls: [name | &1.calls]}})
        if name == "c" and "c" not in before.calls, do: crash(before.attempt, snapshots, call)
        name
      end
    )
  end

  # Kills the attempt's process, which takes its program and this call with it.
  defp crash(attempt, snapshots, call) do
    Billing.await_snapshot(snapshots, call.run_id)
    IO.puts("  the attempt dies in its third call")
    Process.exit(attempt, :kill)
    Process.sleep(:infinity)
  end

  defp answer(request), do: "The word is #{request.messages |> List.last() |> Map.fetch!("content") |> JSON.decode!()}"
end

JournalRedis.run()
