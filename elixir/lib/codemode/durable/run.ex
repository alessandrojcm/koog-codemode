defmodule Codemode.Durable.Run do
  @moduledoc """
  The process that owns one durable run: the Kotlin `JournaledRun` as a GenServer.

  It keeps nothing a crash could lose. Starting it is recovering the run: claim the journal, start the program (from
  the latest snapshot if there is one), and answer its calls from the journal where it can. So a supervisor's restart,
  another node's takeover and the very first start are the same code, and any error here can just crash.
  """
  use GenServer, restart: :transient

  require Logger

  alias Codemode.Durable.Journal
  alias Codemode.Native

  def start_link({run_id, _from} = arg) do
    GenServer.start_link(__MODULE__, arg, name: {:via, Registry, {Codemode.Durable.Registry, run_id}})
  end

  @impl true
  def init({run_id, from}) do
    # Tool tasks are linked, so that killing this process kills them; one that crashes must only fail its call.
    Process.flag(:trap_exit, true)
    {:ok, nil, {:continue, {:claim, run_id, from}}}
  end

  @impl true
  def handle_continue({:claim, run_id, from}, nil) do
    case Journal.claim(run_id, from) do
      {:ok, journal} -> {:noreply, launch(journal)}
      # Finished, or another node's by now.
      :not_claimed -> {:stop, :normal, nil}
    end
  end

  defp launch(journal) do
    id = System.unique_integer([:positive])
    build = Native.snapshot_build()
    journaled = map_size(journal.records)
    if journal.epoch > 1, do: Logger.info("#{journal.run_id}: epoch #{journal.epoch}, #{journaled} results journaled")

    {:ok, native} =
      Native.start(%{
        id: id,
        code: journal.program,
        # Call keys are `<this>:<call id>`. The seed tells this run's from those of a deleted run with its id.
        run_id: "#{journal.run_id}:#{Integer.to_string(journal.seed, 16)}",
        bindings_json: journal.bindings_json,
        tool_names: journal.tools.tools(),
        limits: Native.limits([]),
        determinism: %{seed: journal.seed, start_epoch_ms: journal.start_epoch_ms},
        durable: %{
          journaled: journaled,
          snapshot_every: journal.snapshot_every,
          resume: Journal.snapshot(journal.run_id, build)
        }
      })

    %{
      id: id,
      native: native,
      build: build,
      run_id: journal.run_id,
      epoch: journal.epoch,
      tools: journal.tools,
      next_seq: journaled,
      # call id => %{tool, args_json} with either the seq and result it was answered with, or the token to answer
      calls: journal.records,
      # task ref => call id
      tasks: %{}
    }
  end

  @impl true
  def handle_info({:codemode_call, id, token, call_key, tool, args_json}, %{id: id} = state) do
    call_id = call_key |> String.split(":") |> List.last() |> String.to_integer()

    case state.calls do
      %{^call_id => %{tool: ^tool, args_json: ^args_json, result: result, seq: seq}} ->
        Native.reply(state.native, token, seq, result)
        {:noreply, state}

      # Made again by a run resumed from its own snapshot while the tool still runs: only the last token is waited on.
      %{^call_id => %{tool: ^tool, args_json: ^args_json}} ->
        {:noreply, put_in(state.calls[call_id].token, token)}

      %{^call_id => recorded} ->
        message =
          "call #{call_id}: the journal has #{recorded.tool}(#{recorded.args_json}), " <>
            "the program called #{tool}(#{args_json})"

        finish({:error, {"ReplayDiverged", message}}, :start, state)

      _ ->
        tools = state.tools
        ctx = %{call_key: call_key, run_id: state.run_id}
        task = Task.async(fn -> Codemode.call_tool(&tools.call(tool, &1, ctx), args_json) end)
        call = %{tool: tool, args_json: args_json, token: token}

        {:noreply,
         %{state | calls: Map.put(state.calls, call_id, call), tasks: Map.put(state.tasks, task.ref, call_id)}}
    end
  end

  def handle_info({:codemode_snapshot, id, delivered, bytes}, %{id: id} = state) do
    Journal.put_snapshot(state.run_id, state.build, delivered, bytes)
    {:noreply, state}
  end

  def handle_info({:codemode_done, id, done}, %{id: id} = state) do
    output = if done.error, do: {:error, done.error}, else: {:ok, done.value_json}
    finish(output, done.started_from, state)
  end

  def handle_info({ref, result}, %{tasks: tasks} = state) when is_map_key(tasks, ref) do
    Process.demonitor(ref, [:flush])
    answer(ref, result, state)
  end

  def handle_info({:DOWN, ref, :process, _pid, reason}, %{tasks: tasks} = state) when is_map_key(tasks, ref) do
    answer(ref, {:error, "the tool crashed: #{inspect(reason)}"}, state)
  end

  def handle_info({:EXIT, _pid, _reason}, state), do: {:noreply, state}

  # Journal first, then let the program see it. This process journals one result at a time, which makes the order of
  # the journal the order of delivery.
  defp answer(ref, result, state) do
    {call_id, tasks} = Map.pop!(state.tasks, ref)
    %{tool: tool, args_json: args_json, token: token} = state.calls[call_id]
    seq = state.next_seq

    case Journal.record(state.run_id, state.epoch, call_id, seq, tool, args_json, result) do
      :ok ->
        Native.reply(state.native, token, seq, result)
        answered = %{tool: tool, args_json: args_json, seq: seq, result: result}
        {:noreply, %{state | tasks: tasks, next_seq: seq + 1, calls: Map.put(state.calls, call_id, answered)}}

      :fenced ->
        fenced(state)
    end
  end

  # Stopping aborts the native run, whose owner this process is.
  defp finish(output, started_from, state) do
    case Journal.complete(state.run_id, state.epoch, output, started_from) do
      :ok -> {:stop, :normal, state}
      :fenced -> fenced(state)
    end
  end

  # A shutdown, which a transient child isn't restarted after: the run is someone else's.
  defp fenced(state) do
    Logger.warning("#{state.run_id}: epoch #{state.epoch} was fenced out, stopping")
    {:stop, {:shutdown, :fenced}, state}
  end
end
