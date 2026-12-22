defmodule Codemode.Durable do
  @moduledoc """
  Program runs that survive the death of their process and of their node.

  OTP notices the death and starts a new process; the journal in PostgreSQL (`Codemode.Durable.Journal`) is what the
  new process continues from. The semantics are those of `docs/adr/0001` and `0003`: a tool's result is journaled
  before the program sees it, a new owner replays the program against the journal, and its higher epoch locks the old
  owner out.

  A tool call in flight at a crash is made again, so tools with side effects must dedupe on `ctx.call_key`.
  """
  alias Codemode.Durable.{Journal, Run}

  @doc "The names of the tools a program may call."
  @callback tools() :: [String.t()]

  @doc "Runs a tool. The result must be encodable as JSON. Raising is a thrown `Error` in the program."
  @callback call(name :: String.t(), args :: map(), ctx :: %{call_key: String.t(), run_id: String.t()}) :: term()

  @doc """
  Starts run `run_id` of `code` on this node, or returns `:ok` if it exists already with the same program.

  `tools` is a module with this behaviour. It is journaled by name, since any node may have to continue the run.
  Options: `:bindings`, and `:snapshot_every` (results between snapshots; none by default).
  """
  def start(run_id, code, tools, opts \\ []) do
    case Journal.create(run_id, code, tools, opts) do
      :created -> start_owner(run_id, nil)
      :exists -> :ok
      :mismatch -> {:error, :program_mismatch}
    end
  end

  @doc """
  Waits for the run's output, wherever in the cluster it finishes: `{:ok, value}`, `{:error, {kind, message}}`, or
  `{:error, :timeout}`.
  """
  def await(run_id, timeout \\ 30_000) do
    deadline = System.monotonic_time(:millisecond) + timeout
    poll(run_id, deadline)
  end

  defp poll(run_id, deadline) do
    case Journal.output(run_id) do
      nil ->
        if System.monotonic_time(:millisecond) > deadline do
          {:error, :timeout}
        else
          Process.sleep(25)
          poll(run_id, deadline)
        end

      output ->
        output
    end
  end

  @doc "The process that owns the run on this node, if one does."
  def whereis(run_id) do
    case Registry.lookup(Codemode.Durable.Registry, run_id) do
      [{pid, _}] -> pid
      [] -> nil
    end
  end

  @doc false
  # `from` is the epoch to take the run over from, so that of several nodes trying only one succeeds.
  def start_owner(run_id, from) do
    case DynamicSupervisor.start_child(Codemode.Durable.RunSupervisor, {Run, {run_id, from}}) do
      {:ok, _} -> :ok
      {:error, {:already_started, _}} -> :ok
      {:error, reason} -> {:error, reason}
    end
  end
end
