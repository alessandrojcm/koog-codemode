defmodule Codemode.Run do
  @moduledoc false
  # The process that runs one program: it answers the native run's calls, each tool in a linked task of its own, and
  # journals their results if the run is durable. It ends with the process that asked for the run, which ends the native
  # run and the tools too.
  #
  # It handles one result at a time, journaling it before the program sees it, which makes the order of the journal the
  # order of delivery.
  use GenServer, restart: :temporary

  alias Codemode.Durable.JournaledRun
  alias Codemode.{Context, Limits, Native, ProgramCall, ReplayDivergedError, Result, RunCrashedError, Tool}

  @enforce_keys [:code, :tools, :limits, :origin, :key_prefix]
  # `origin` is the `ProgramCall` every call's is made from; `journaled` is the `JournaledRun` of a durable run.
  defstruct [:code, :tools, :limits, :origin, :key_prefix, :inputs_json, :journaled]

  @type outcome :: %{
          result: {:ok, Result.t()} | {:error, Exception.t()},
          journaled: struct() | nil,
          started_from: term()
        }

  @doc "Runs the program and waits for it."
  @spec execute(%__MODULE__{}) :: outcome()
  def execute(%__MODULE__{} = program) do
    reply_to = make_ref()
    {:ok, pid} = GenServer.start(__MODULE__, {program, self(), reply_to, Context.capture()})
    monitor = Process.monitor(pid)

    receive do
      {^reply_to, outcome} ->
        Process.demonitor(monitor, [:flush])
        outcome

      {:DOWN, ^monitor, :process, _pid, reason} ->
        %{result: {:error, %RunCrashedError{reason: reason}}, journaled: program.journaled, started_from: :start}
    end
  end

  @impl true
  def init({program, caller, reply_to, context}) do
    # A tool's process is linked, to end with this one; its crash must only fail its call.
    Process.flag(:trap_exit, true)
    Context.restore(context)

    state = %{
      program: program,
      caller: caller,
      caller_monitor: Process.monitor(caller),
      reply_to: reply_to,
      context: context,
      id: System.unique_integer([:positive]),
      native: nil,
      journaled: program.journaled,
      # call index => %{tool, args_json, token: what to answer, or answer: {index, result}}
      calls: %{},
      # Calls waiting for one of `max_concurrent_tool_calls`.
      waiting: :queue.new(),
      # ref of a tool's task => call index
      running: %{},
      # Without a journal, the calls that completed, latest first.
      completed: [],
      # The exception that is ending the run: the program must not see it, so nothing is answered from then on.
      fatal: nil,
      # The task saving a snapshot, and the latest snapshot taken meanwhile.
      saving: nil,
      unsaved: nil
    }

    {:ok, state, {:continue, :start}}
  end

  @impl true
  def handle_continue(:start, %{program: program} = state) do
    options =
      if state.journaled, do: JournaledRun.native_options(state.journaled), else: %{determinism: nil, durable: nil}

    arg = %{
      id: state.id,
      code: program.code,
      run_id: program.key_prefix,
      bindings_json: program.inputs_json && ~s({"inputs":#{program.inputs_json}}),
      tool_names: Enum.map(program.tools, & &1.name),
      limits: Limits.native(program.limits)
    }

    {:ok, native} = arg |> Map.merge(options) |> Native.start()
    {:noreply, %{state | native: native}}
  end

  @impl true
  def handle_info({:codemode_call, id, _token, _key, _tool, _args}, %{id: id, fatal: fatal} = state) when fatal != nil,
    do: {:noreply, state}

  def handle_info({:codemode_call, id, token, call_key, tool, args_json}, %{id: id} = state) do
    index = call_key |> String.replace_prefix(state.program.key_prefix <> ":", "") |> String.to_integer()

    case state.calls do
      # Taking a snapshot drops the calls in flight, and the resumed run makes them again under new tokens.
      %{^index => %{tool: ^tool, args_json: ^args_json} = call} ->
        {:noreply, made_again(state, index, call, token)}

      %{^index => call} ->
        detail = "the call was made as #{call.tool}(#{call.args_json}), then again as #{tool}(#{args_json})"
        {:noreply, stop_program(state, JournaledRun.diverged(state.journaled, index, detail))}

      _new ->
        state = put_in(state.calls[index], %{tool: tool, args_json: args_json, token: token, answer: nil})
        {:noreply, first_made(state, index)}
    end
  end

  def handle_info({:codemode_snapshot, id, delivered, bytes}, %{id: id} = state) do
    snapshot = JournaledRun.snapshot(state.journaled, delivered, bytes)
    {:noreply, save(%{state | unsaved: snapshot || state.unsaved})}
  end

  def handle_info({:codemode_done, id, done}, %{id: id} = state) do
    stop_tools(state)

    if state.journaled do
      with {:snapshot_rejected, reason} <- done.started_from,
           do: JournaledRun.replay_from_start(state.journaled, "its snapshot #{reason}")
    end

    result = result(state, done)
    finish_saving(state, result)
    result = record_result(state, result)
    send(state.caller, {state.reply_to, %{result: result, journaled: state.journaled, started_from: done.started_from}})
    {:stop, :normal, state}
  end

  def handle_info({ref, _saved}, %{saving: %Task{ref: ref}} = state) do
    Process.demonitor(ref, [:flush])
    {:noreply, save(%{state | saving: nil})}
  end

  def handle_info({:DOWN, ref, :process, _pid, _reason}, %{saving: %Task{ref: ref}} = state),
    do: {:noreply, save(%{state | saving: nil})}

  def handle_info({ref, result}, %{running: running} = state) when is_map_key(running, ref) do
    Process.demonitor(ref, [:flush])
    {:noreply, tool_ended(state, ref, result)}
  end

  def handle_info({:DOWN, ref, :process, _pid, reason}, %{running: running} = state) when is_map_key(running, ref),
    do: {:noreply, tool_ended(state, ref, {:error, "the tool's process died: #{inspect(reason)}"})}

  # The native run ends with this process, its owner.
  def handle_info({:DOWN, ref, :process, _pid, _reason}, %{caller_monitor: ref} = state) do
    stop_tools(state)
    {:stop, :normal, state}
  end

  def handle_info(_exit_or_late_message, state), do: {:noreply, state}

  defp made_again(state, index, %{answer: nil}, token), do: put_in(state.calls[index].token, token)

  defp made_again(state, _index, %{answer: {delivery_index, result}}, token) do
    Native.reply(state.native, token, delivery_index, result)
    state
  end

  defp first_made(%{journaled: nil} = state, index), do: run_live(state, index)

  defp first_made(state, index) do
    call = state.calls[index]

    case JournaledRun.answer(state.journaled, index, call.tool, call.args_json) do
      {:recorded, delivery_index, result, journaled} ->
        answer(%{state | journaled: journaled}, index, delivery_index, result)

      {:live, journaled} ->
        run_live(%{state | journaled: journaled}, index)

      {:error, %ReplayDivergedError{} = error} ->
        stop_program(state, error)
    end
  end

  defp run_live(state, index) do
    limit = state.program.limits.max_concurrent_tool_calls
    call = state.calls[index]

    cond do
      # Only a durable run's calls come here with other arguments. The program sees a TypeError whatever the answer is;
      # the record gives it its place in delivery order.
      not String.starts_with?(call.args_json, "{") ->
        ended(state, index, {:error, "tools.#{call.tool} takes one object of named arguments"})

      limit != nil and map_size(state.running) >= limit ->
        update_in(state.waiting, &:queue.in(index, &1))

      true ->
        start_tool(state, index, call)
    end
  end

  defp start_tool(state, index, call) do
    tool = Enum.find(state.program.tools, &(&1.name == call.tool))
    %ProgramCall{} = origin = state.program.origin
    origin = %{origin | call_index: index, call_key: "#{state.program.key_prefix}:#{index}"}
    context = state.context

    task =
      Task.async(fn ->
        Context.restore(context)
        Codemode.Telemetry.tool(tool, JSON.decode!(call.args_json), origin, &Tool.call/3)
      end)

    put_in(state.running[task.ref], {index, task.pid})
  end

  defp tool_ended(state, ref, result) do
    {{index, _pid}, running} = Map.pop!(state.running, ref)
    state = %{state | running: running}

    # After a failure no result is journaled, and no call may run: its effect could not be journaled.
    if state.fatal, do: state, else: state |> ended(index, result) |> run_next()
  end

  defp run_next(%{fatal: nil} = state) do
    case :queue.out(state.waiting) do
      {{:value, index}, waiting} -> run_live(%{state | waiting: waiting}, index)
      {:empty, _waiting} -> state
    end
  end

  defp run_next(state), do: state

  defp ended(%{journaled: nil} = state, index, result) do
    call = state.calls[index]
    state = update_in(state.completed, &[Result.Call.new(call.tool, call.args_json, result) | &1])
    answer(state, index, nil, result)
  end

  defp ended(state, index, result) do
    call = state.calls[index]

    case JournaledRun.record(state.journaled, index, call.tool, call.args_json, result) do
      {:ok, delivery_index, journaled} -> answer(%{state | journaled: journaled}, index, delivery_index, result)
      {:error, error} -> stop_program(state, error)
    end
  end

  defp answer(state, index, delivery_index, result) do
    Native.reply(state.native, state.calls[index].token, delivery_index, result)
    put_in(state.calls[index].answer, {delivery_index, result})
  end

  # Ends the run without the program seeing why. The native run's last message then ends this process.
  defp stop_program(state, error) do
    Native.abort(state.native)
    stop_tools(state)
    %{state | fatal: error}
  end

  defp stop_tools(state) do
    for {_index, pid} <- Map.values(state.running), do: Process.exit(pid, :kill)
    :ok
  end

  defp result(%{fatal: error}, _done) when error != nil, do: {:error, error}

  defp result(state, %{divergence: divergence}) when divergence != nil,
    do: {:error, JournaledRun.native_divergence(state.journaled, divergence)}

  defp result(_state, %{error: nil} = done), do: {:ok, Result.success(done.value_json || "null", done.logs)}

  defp result(state, %{error: {kind, message}} = done) do
    calls = if state.journaled, do: JournaledRun.completed_calls(state.journaled), else: Enum.reverse(state.completed)

    {:ok,
     %Result.Failure{
       kind: kind,
       message: list_tools(message, state.program.tools),
       limit: Limits.describe(state.program.limits, kind),
       logs: done.logs,
       calls: calls
     }}
  end

  defp record_result(%{journaled: journaled}, {:ok, result}) when journaled != nil do
    with :ok <- JournaledRun.complete(journaled, result), do: {:ok, result}
  end

  defp record_result(_state, result), do: result

  # The runtime's message for a `tools.<name>` that doesn't exist, with those that do.
  defp list_tools(message, tools) do
    Regex.replace(~r/tools\.([A-Za-z_$][\w$]*) is not a function\./, message, fn sentence, name ->
      names = Enum.map(tools, & &1.name)

      cond do
        name in names -> sentence
        names == [] -> "#{sentence} There are no tools."
        true -> "#{sentence} The tools are #{Enum.join(names, ", ")}."
      end
    end)
  end

  # Snapshots are saved one at a time in the background; one that a newer overtakes meanwhile is dropped.
  defp save(%{saving: nil, unsaved: snapshot} = state) when snapshot != nil do
    journaled = state.journaled
    %{state | saving: Task.async(fn -> JournaledRun.put_snapshot(journaled, snapshot) end), unsaved: nil}
  end

  defp save(state), do: state

  # No save may come after the snapshots of a finished run are deleted. If the run stops unfinished, its recovery can
  # use the latest one.
  defp finish_saving(state, result) do
    if state.saving, do: Task.yield(state.saving, 5_000) || Task.shutdown(state.saving, :brutal_kill)
    if match?({:error, _}, result) and state.unsaved, do: JournaledRun.put_snapshot(state.journaled, state.unsaved)
    :ok
  end
end
