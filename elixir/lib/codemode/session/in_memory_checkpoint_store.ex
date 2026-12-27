defmodule Codemode.Session.InMemoryCheckpointStore do
  @moduledoc """
  A `Codemode.Session.CheckpointStore` in a process of this node. See `Codemode.Durable.InMemoryJournalStore` for how to
  start it.
  """
  @behaviour Codemode.Session.CheckpointStore

  use Agent

  alias Codemode.Session.CheckpointStore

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
