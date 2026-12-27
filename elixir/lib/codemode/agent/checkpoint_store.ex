defmodule Codemode.Agent.CheckpointStore do
  @moduledoc """
  Where a durable `Codemode.Agent` keeps its sessions' messages: `Codemode.Agent.InMemoryCheckpointStore`,
  `Codemode.Agent.PostgresCheckpointStore`, or your own. A store is a struct whose module has this behaviour.

  An attempt claims the session with its epoch before it reads it. From then on an attempt with a lower epoch, which may
  still run on a node taken for dead, gets a `Codemode.FencedOutError` from both functions. Equal epochs share the
  session: attempts that never overlap all have epoch 0.
  """
  @type t :: struct()

  @doc "Raises the session's epoch to `epoch` and returns its messages, or `nil` if it has none."
  @callback claim(t(), session_id :: String.t(), epoch :: non_neg_integer()) ::
              {:ok, [map()] | nil} | {:error, Exception.t()}

  @doc "Replaces the session's messages, if `epoch` is still its epoch. Returns once that is durable."
  @callback save(t(), session_id :: String.t(), epoch :: non_neg_integer(), messages :: [map()]) ::
              :ok | {:error, Exception.t()}

  @doc "Forgets the session."
  @callback delete(t(), session_id :: String.t()) :: :ok | {:error, Exception.t()}

  @doc false
  def claim(%store{} = s, session_id, epoch), do: store.claim(s, session_id, epoch)
  @doc false
  def save(%store{} = s, session_id, epoch, messages), do: store.save(s, session_id, epoch, messages)
  @doc false
  def delete(%store{} = s, session_id), do: store.delete(s, session_id)

  @doc false
  def fenced(session_id, epoch) do
    {:error,
     %Codemode.FencedOutError{run_id: session_id, epoch: epoch, reason: "a later attempt has the session's checkpoint"}}
  end
end

defmodule Codemode.Agent.InMemoryCheckpointStore do
  @moduledoc """
  A `Codemode.Agent.CheckpointStore` in a process of this node. See `Codemode.Durable.InMemoryJournalStore` for how to
  start it.
  """
  @behaviour Codemode.Agent.CheckpointStore

  use Agent

  alias Codemode.Agent.CheckpointStore

  @enforce_keys [:server]
  defstruct [:server]

  @type t :: %__MODULE__{server: GenServer.server()}

  def start_link(opts \\ []), do: Agent.start_link(fn -> %{} end, opts)

  @doc "The store kept by process `server`."
  @spec new(GenServer.server()) :: t()
  def new(server), do: %__MODULE__{server: server}

  @impl true
  def claim(store, session_id, epoch) do
    Agent.get_and_update(store.server, fn sessions ->
      case Map.get(sessions, session_id, {0, nil}) do
        {current, _json} when current > epoch -> {CheckpointStore.fenced(session_id, epoch), sessions}
        {_current, json} -> {{:ok, json && JSON.decode!(json)}, Map.put(sessions, session_id, {epoch, json})}
      end
    end)
  end

  @impl true
  def save(store, session_id, epoch, messages) do
    # JSON here too, so that what comes back is the same as from a database.
    json = JSON.encode!(messages)

    Agent.get_and_update(store.server, fn sessions ->
      case sessions do
        %{^session_id => {^epoch, _json}} -> {:ok, Map.put(sessions, session_id, {epoch, json})}
        _other -> {CheckpointStore.fenced(session_id, epoch), sessions}
      end
    end)
  end

  @impl true
  def delete(store, session_id), do: Agent.update(store.server, &Map.delete(&1, session_id))
end

if Code.ensure_loaded?(Postgrex) do
  defmodule Codemode.Agent.PostgresCheckpointStore do
    @moduledoc "A `Codemode.Agent.CheckpointStore` in PostgreSQL. See `Codemode.Durable.Postgres` for the table."
    @behaviour Codemode.Agent.CheckpointStore

    alias Codemode.Agent.CheckpointStore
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
