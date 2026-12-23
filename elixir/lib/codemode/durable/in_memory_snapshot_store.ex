defmodule Codemode.Durable.InMemorySnapshotStore do
  @moduledoc "A `Codemode.Durable.SnapshotStore` in a process of this node; see `Codemode.Durable.InMemoryJournalStore`."
  @behaviour Codemode.Durable.SnapshotStore

  use Agent

  @enforce_keys [:server]
  defstruct [:server]

  @type t :: %__MODULE__{server: GenServer.server()}

  def start_link(opts \\ []), do: Agent.start_link(fn -> %{} end, opts)

  @doc "The store kept by process `server`."
  @spec new(GenServer.server()) :: t()
  def new(server), do: %__MODULE__{server: server}

  @impl true
  def put(store, snapshot) do
    # Of equals, the first: `max_by/2` returns the earlier.
    later = &Enum.max_by([&1, snapshot], fn kept -> kept.delivered end)
    Agent.update(store.server, &Map.update(&1, {snapshot.run_id, snapshot.build}, snapshot, later))
  end

  @impl true
  def latest(store, run_id, build), do: {:ok, Agent.get(store.server, &Map.get(&1, {run_id, build}))}

  @impl true
  def delete(store, run_id) do
    Agent.update(store.server, &Map.reject(&1, fn {{id, _build}, _snapshot} -> id == run_id end))
  end
end
