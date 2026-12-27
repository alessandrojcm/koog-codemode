if Code.ensure_loaded?(Postgrex) do
  defmodule Codemode.Session.PostgresCheckpointStore do
    @moduledoc "A `Codemode.Session.CheckpointStore` in PostgreSQL. See `Codemode.Durable.Postgres` for the table."
    @behaviour Codemode.Session.CheckpointStore

    alias Codemode.Session.CheckpointStore
    alias Codemode.Durable.Postgres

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
    def claim(store, session_id, epoch) do
      sql = """
      INSERT INTO #{store.prefix}checkpoints AS c (session_id, epoch) VALUES ($1, $2)
      ON CONFLICT (session_id) DO UPDATE SET epoch = EXCLUDED.epoch WHERE c.epoch <= EXCLUDED.epoch
      RETURNING messages
      """

      case Postgrex.query(store.conn, sql, [session_id, epoch]) do
        {:ok, %{rows: [[json]]}} -> {:ok, json && JSON.decode!(json)}
        {:ok, %{rows: []}} -> CheckpointStore.fenced(session_id, epoch)
        {:error, error} -> {:error, error}
      end
    end

    @impl true
    def save(store, session_id, epoch, messages) do
      sql = "UPDATE #{store.prefix}checkpoints SET messages = $3 WHERE session_id = $1 AND epoch = $2"

      case Postgrex.query(store.conn, sql, [session_id, epoch, JSON.encode!(messages)]) do
        {:ok, %{num_rows: 1}} -> :ok
        {:ok, %{num_rows: 0}} -> CheckpointStore.fenced(session_id, epoch)
        {:error, error} -> {:error, error}
      end
    end

    @impl true
    def delete(store, session_id) do
      sql = "DELETE FROM #{store.prefix}checkpoints WHERE session_id = $1"
      with {:ok, _result} <- Postgrex.query(store.conn, sql, [session_id]), do: :ok
    end
  end
end
