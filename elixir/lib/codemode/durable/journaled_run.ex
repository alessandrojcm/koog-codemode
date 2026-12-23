defmodule Codemode.Durable.JournaledRun do
  @moduledoc false
  # A durable run this process owns, from its claim until it finishes: what its journal holds, and what to answer calls
  # with. `Codemode.Run` drives it.
  require Logger

  alias Codemode.Durable.{Journal, JournalStore, SnapshotStore}
  alias Codemode.Durable.Journal.{Header, RecordedCall}
  alias Codemode.Durable.SnapshotStore.Snapshot
  alias Codemode.{FencedOutError, JournalError, ProgramMismatchError, ReplayDivergedError, Result}

  @enforce_keys [:durable, :header, :epoch, :recorded, :calls, :next_index]
  defstruct [:durable, :header, :epoch, :recorded, :calls, :next_index, :snapshot, replayed: 0, live: 0, started: 0]

  @doc """
  Claims run `run_id` for the program with `hash`: `{:running, run}`, `{:finished, result, epoch}` if it had finished, or
  `{:error, exception}`.
  """
  def claim(durable, run_id, epoch, hash, code_mode_tool) do
    header = %Header{
      run_id: run_id,
      program_hash: hash,
      random_seed: random_seed(),
      started_at_ms: System.system_time(:millisecond),
      code_mode_tool: code_mode_tool
    }

    # Read before claiming, so that a mismatched program doesn't fence out the run's rightful owner.
    with {:ok, before} <- JournalStore.read(durable.journal, run_id),
         :ok <- check_program(before, hash),
         {:ok, journal} <- claim_or_finished(durable.journal, header, epoch),
         :ok <- check_program(journal, hash) do
      if journal.result_json,
        do: {:finished, Result.from_json!(journal.result_json), journal.epoch},
        else: own(durable, journal)
    end
  end

  # An epoch too low for a finished run fences nobody: its result is safe to return.
  defp claim_or_finished(store, header, epoch) do
    with {:error, %FencedOutError{}} = fenced <- JournalStore.claim(store, header, epoch) do
      case JournalStore.read(store, header.run_id) do
        {:ok, %Journal{result_json: json} = journal} when json != nil -> {:ok, journal}
        _unfinished -> fenced
      end
    end
  end

  defp check_program(nil, _hash), do: :ok
  defp check_program(%Journal{header: %{program_hash: hash}}, hash), do: :ok
  defp check_program(%Journal{header: header}, _hash), do: {:error, %ProgramMismatchError{run_id: header.run_id}}

  defp own(durable, journal) do
    recorded = Map.new(journal.calls, &{&1.call_index, &1})
    count = length(journal.calls)

    if map_size(recorded) == count and Enum.map(journal.calls, & &1.delivery_index) == Enum.to_list(0..(count - 1)//1) do
      run = %__MODULE__{
        durable: durable,
        header: journal.header,
        epoch: journal.epoch,
        recorded: recorded,
        calls: Enum.reverse(journal.calls),
        next_index: count
      }

      {:running, %{run | snapshot: latest_snapshot(run)}}
    else
      {:error, %JournalError{message: "Program run #{journal.header.run_id}'s journal is corrupt"}}
    end
  end

  @doc "A 64-bit seed, signed as stores keep it."
  def random_seed do
    <<seed::signed-64>> = :crypto.strong_rand_bytes(8)
    seed
  end

  @doc "What the run's call keys start with."
  def key_prefix(run), do: "#{run.header.run_id}:#{Header.generation(run.header)}"

  @doc "The native run's determinism and durability options."
  def native_options(run) do
    <<seed::unsigned-64>> = <<run.header.random_seed::64>>

    %{
      determinism: %{seed: seed, start_epoch_ms: run.header.started_at_ms},
      durable: %{
        journaled: run.next_index,
        snapshot_every: run.durable.snapshots && run.durable.snapshot_every,
        resume: run.snapshot && {run.snapshot.delivered, run.snapshot.bytes}
      }
    }
  end

  @doc "How the journal answers a call: `{:recorded, index, result, run}`, `{:live, run}` or `{:error, exception}`."
  def answer(run, call_index, tool, args_json) do
    case run.recorded do
      %{^call_index => %{tool: ^tool, args_json: ^args_json} = call} ->
        {:recorded, call.delivery_index, call.result, %{run | replayed: run.replayed + 1}}

      %{^call_index => call} ->
        detail = "the journal has #{call.tool}(#{call.args_json}), the program called #{tool}(#{args_json})"
        {:error, diverged(run, call_index, detail)}

      _none ->
        {:live, %{run | started: run.started + 1}}
    end
  end

  @doc "Appends a live call's result: `{:ok, index, run}` once it is durable, or `{:error, exception}`."
  def record(run, call_index, tool, args_json, result) do
    call = %RecordedCall{
      call_index: call_index,
      delivery_index: run.next_index,
      tool: tool,
      args_json: args_json,
      result: result
    }

    with :ok <- JournalStore.record_call(run.durable.journal, run.header.run_id, run.epoch, call) do
      {:ok, run.next_index, %{run | calls: [call | run.calls], next_index: run.next_index + 1, live: run.live + 1}}
    end
  end

  @doc "The journal's calls, as a failed program's result lists them."
  def completed_calls(run),
    do: run.calls |> Enum.reverse() |> Enum.map(&Result.Call.new(&1.tool, &1.args_json, &1.result))

  @doc "Records the run's result, then deletes its snapshots."
  def complete(run, result) do
    with :ok <- JournalStore.complete(run.durable.journal, run.header.run_id, run.epoch, Result.to_json(result)) do
      if run.durable.snapshots,
        do: guard(run, "delete its snapshots", fn -> SnapshotStore.delete(run.durable.snapshots, run.header.run_id) end)

      :ok
    end
  end

  @doc "The exception for the divergence the native run reported."
  def native_divergence(run, {:stalled, index}) do
    detail =
      "the replay stalled: the journal delivered this call's result as result #{index}, but the program never made the " <>
        "call, so no later result can reach it"

    diverged(run, call_index_of(run, index), detail)
  end

  def native_divergence(run, {:repeated, index}) do
    detail = "result #{index}, this call's, was answered again after the program had received it"
    diverged(run, call_index_of(run, index), detail)
  end

  defp call_index_of(run, delivery_index),
    do: Enum.find_value(run.calls, &(&1.delivery_index == delivery_index && &1.call_index))

  @doc "The exception for a call that isn't the one the run made before."
  def diverged(run, call_index, detail),
    do: %ReplayDivergedError{run_id: run.header.run_id, call_index: call_index, detail: detail}

  @doc "The snapshot of `bytes`, or `nil` if it claims results that aren't journaled, which would be a bug."
  def snapshot(run, delivered, bytes) do
    if delivered <= run.next_index do
      %Snapshot{run_id: run.header.run_id, build: Snapshot.current_build(), delivered: delivered, bytes: bytes}
    else
      Logger.error("Program run #{run.header.run_id}: a snapshot covers #{delivered} results, more than are journaled")
      nil
    end
  end

  @doc "Saves a snapshot; a failure is only logged."
  def put_snapshot(run, snapshot),
    do: guard(run, "save a snapshot", fn -> SnapshotStore.put(run.durable.snapshots, snapshot) end)

  # A snapshot covers at least one result, so an empty journal has none worth reading.
  defp latest_snapshot(%{durable: %{snapshots: nil}}), do: nil
  defp latest_snapshot(%{next_index: 0}), do: nil

  defp latest_snapshot(run) do
    build = Snapshot.current_build()
    read = fn -> SnapshotStore.latest(run.durable.snapshots, run.header.run_id, build) end

    case guard(run, "read its latest snapshot", read) do
      {:ok, %Snapshot{} = snapshot} ->
        if problem = problem(snapshot, run, build),
          do: replay_from_start(run, "its snapshot #{problem}"),
          else: snapshot

      _none ->
        nil
    end
  end

  defp problem(snapshot, run, build) do
    cond do
      snapshot.run_id != run.header.run_id -> "belongs to program run #{snapshot.run_id}"
      snapshot.build != build -> "was written by another build, #{snapshot.build}"
      snapshot.delivered < 1 -> "covers no results"
      snapshot.delivered > run.next_index -> "covers #{snapshot.delivered} results, more than the journal holds"
      true -> nil
    end
  end

  @doc "Logs that the run can't use its snapshot. Returns `nil`."
  def replay_from_start(run, reason) do
    Logger.warning("Program run #{run.header.run_id} replays its journal from the start: #{reason}")
    nil
  end

  # Snapshots only save time, so whatever goes wrong with a store of them, its process being gone included, is logged.
  defp guard(run, what, fun) do
    case fun.() do
      {:error, error} -> could_not(run, what, Exception.message(error))
      result -> result
    end
  rescue
    error -> could_not(run, what, Exception.message(error))
  catch
    :exit, reason -> could_not(run, what, inspect(reason))
  end

  defp could_not(run, what, reason) do
    Logger.warning("Program run #{run.header.run_id} could not #{what} and carries on: #{reason}")
    nil
  end
end
