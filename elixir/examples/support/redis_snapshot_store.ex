defmodule Codemode.Examples.RedisSnapshotStore do
  @moduledoc """
  A `Codemode.Durable.SnapshotStore` in Redis; see `Codemode.Examples.Redis`. Snapshots only save time, so they wait for
  no disk or replica.
  """
  @behaviour Codemode.Durable.SnapshotStore

  alias Codemode.Durable.SnapshotStore.Snapshot
  alias Codemode.Examples.Redis

  @enforce_keys [:conn, :prefix]
  defstruct [:conn, :prefix]

  @type t :: %__MODULE__{conn: Redix.connection(), prefix: String.t()}

  @doc "The store over `conn`, a `Redix` connection. Option: `:prefix`."
  @spec new(Redix.connection(), keyword()) :: t()
  def new(conn, opts \\ []), do: %__MODULE__{conn: conn, prefix: Redis.validate_prefix!(opts)}

  @impl true
  def put(store, snapshot) do
    args = [snapshot.build, snapshot.delivered, snapshot.bytes]
    with {:ok, _stored, _waited} <- Redis.run(store.conn, :snapshot_put, [key(store, snapshot.run_id)], args), do: :ok
  end

  @impl true
  def latest(store, run_id, build) do
    case Redix.command(store.conn, ["HMGET", key(store, run_id), "delivered:#{build}", "bytes:#{build}"]) do
      {:ok, [nil, _bytes]} ->
        {:ok, nil}

      {:ok, [delivered, bytes]} ->
        {:ok, %Snapshot{run_id: run_id, build: build, delivered: String.to_integer(delivered), bytes: bytes}}

      {:error, error} ->
        {:error, error}
    end
  end

  @impl true
  def delete(store, run_id) do
    with {:ok, _deleted} <- Redix.command(store.conn, ["DEL", key(store, run_id)]), do: :ok
  end

  defp key(store, run_id), do: Redis.key(store.prefix, run_id, "snapshots")
end
