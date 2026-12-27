if Code.ensure_loaded?(Postgrex) do
  defmodule Codemode.Durable.PostgresSnapshotStore do
    @moduledoc "A `Codemode.Durable.SnapshotStore` in PostgreSQL. See `Codemode.Durable.Postgres` for the table."
    @behaviour Codemode.Durable.SnapshotStore

    alias Codemode.Durable.Postgres
    alias Codemode.Durable.SnapshotStore.Snapshot

    @enforce_keys [:conn, :prefix]
    defstruct [:conn, :prefix]

    @type t :: %__MODULE__{conn: Postgrex.conn(), prefix: String.t()}

    @doc "The store over `conn`, a `Postgrex` pool. Option: `:prefix`."
    @spec new(Postgrex.conn(), keyword()) :: t()
    def new(conn, opts \\ []) do
      opts = Keyword.validate!(opts, prefix: Postgres.default_prefix())
      %__MODULE__{conn: conn, prefix: Postgres.validate_prefix!(opts[:prefix])}
    end

    @impl true
    def put(store, %Snapshot{} = snapshot) do
      sql = """
      INSERT INTO #{store.prefix}snapshots AS s (run_id, build, delivered, bytes) VALUES ($1, $2, $3, $4)
      ON CONFLICT (run_id, build) DO UPDATE SET delivered = EXCLUDED.delivered, bytes = EXCLUDED.bytes
      WHERE s.delivered < EXCLUDED.delivered
      """

      params = [snapshot.run_id, snapshot.build, snapshot.delivered, snapshot.bytes]
      with {:ok, _result} <- Postgrex.query(store.conn, sql, params), do: :ok
    end

    @impl true
    def latest(store, run_id, build) do
      sql = "SELECT delivered, bytes FROM #{store.prefix}snapshots WHERE run_id = $1 AND build = $2"

      case Postgrex.query(store.conn, sql, [run_id, build]) do
        {:ok, %{rows: [[delivered, bytes]]}} ->
          {:ok, %Snapshot{run_id: run_id, build: build, delivered: delivered, bytes: bytes}}

        {:ok, %{rows: []}} ->
          {:ok, nil}

        {:error, error} ->
          {:error, error}
      end
    end

    @impl true
    def delete(store, run_id) do
      sql = "DELETE FROM #{store.prefix}snapshots WHERE run_id = $1"
      with {:ok, _result} <- Postgrex.query(store.conn, sql, [run_id]), do: :ok
    end
  end
end
