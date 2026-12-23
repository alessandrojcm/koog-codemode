defmodule Codemode.Durable.SnapshotStore do
  @moduledoc """
  Where durable runs' snapshots live: `Codemode.Durable.InMemorySnapshotStore`,
  `Codemode.Durable.PostgresSnapshotStore`, or your own. A store is a struct whose module has this behaviour.

  Snapshots only save time (ADR 0003): the journal stays the source of truth, so they need no fencing, and a failure
  here is logged and the run carries on.
  """

  defmodule Snapshot do
    @moduledoc """
    A saved VM state after the first `:delivered` results. Only a node with the same `:build` of the runtime
    (`current_build/0`) resumes it. Treat `:bytes` like code: an edited snapshot controls the resumed run.
    """
    @enforce_keys [:run_id, :build, :delivered, :bytes]
    defstruct [:run_id, :build, :delivered, :bytes]
    @type t :: %__MODULE__{run_id: String.t(), build: String.t(), delivered: pos_integer(), bytes: binary()}

    @doc "The build every snapshot of this library is written by."
    @spec current_build() :: String.t()
    def current_build, do: Codemode.Native.snapshot_build()
  end

  @type t :: struct()

  @doc "Saves a snapshot, unless the store has one of the same run and build with as many delivered results or more."
  @callback put(t(), Snapshot.t()) :: :ok | {:error, Exception.t()}

  @doc "The run's snapshot by `build` with the most delivered results, or `nil`."
  @callback latest(t(), run_id :: String.t(), build :: String.t()) ::
              {:ok, Snapshot.t() | nil} | {:error, Exception.t()}

  @doc "Removes the run's snapshots, of every build."
  @callback delete(t(), run_id :: String.t()) :: :ok | {:error, Exception.t()}

  @doc false
  def put(%store{} = s, snapshot), do: store.put(s, snapshot)
  @doc false
  def latest(%store{} = s, run_id, build), do: store.latest(s, run_id, build)
  @doc false
  def delete(%store{} = s, run_id), do: store.delete(s, run_id)
end
