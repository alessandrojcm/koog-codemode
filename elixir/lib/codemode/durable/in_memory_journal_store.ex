defmodule Codemode.Durable.InMemoryJournalStore do
  @moduledoc """
  A `Codemode.Durable.JournalStore` in a process of this node: runs survive the crash of whatever runs them, and are
  lost with the process. Start it in a supervision tree, `{InMemoryJournalStore, name: MyJournal}`, and use
  `InMemoryJournalStore.new(MyJournal)` as the store.
  """
  @behaviour Codemode.Durable.JournalStore

  use GenServer

  alias Codemode.Durable.Journal
  alias Codemode.{FencedOutError, JournalError}

  @enforce_keys [:server]
  defstruct [:server]

  @type t :: %__MODULE__{server: GenServer.server()}

  def start_link(opts \\ []), do: GenServer.start_link(__MODULE__, nil, opts)

  @doc "The store kept by process `server`."
  @spec new(GenServer.server()) :: t()
  def new(server), do: %__MODULE__{server: server}

  @impl true
  def claim(store, header, epoch), do: GenServer.call(store.server, {:claim, header, epoch})
  @impl true
  def record_call(store, run_id, epoch, call), do: GenServer.call(store.server, {:record, run_id, epoch, call})
  @impl true
  def complete(store, run_id, epoch, json), do: GenServer.call(store.server, {:complete, run_id, epoch, json})
  @impl true
  def read(store, run_id), do: GenServer.call(store.server, {:read, run_id})
  @impl true
  def list_run_ids(store, prefix), do: GenServer.call(store.server, {:list, prefix})
  @impl true
  def delete(store, run_id), do: GenServer.call(store.server, {:delete, run_id})
  @impl true
  def delete_finished_before(store, prefix, ms), do: GenServer.call(store.server, {:delete_finished, prefix, ms})

  # run id => journal, its calls latest first, with the call indexes it holds
  @impl GenServer
  def init(nil), do: {:ok, %{}}

  @impl GenServer
  def handle_call({:claim, header, epoch}, _from, runs) do
    {journal, indexes} = Map.get(runs, header.run_id, {%Journal{header: header, epoch: 0}, MapSet.new()})
    next = epoch || journal.epoch + 1

    if next > journal.epoch do
      journal = %{journal | epoch: next}
      {:reply, {:ok, in_order(journal)}, Map.put(runs, header.run_id, {journal, indexes})}
    else
      reason = "the run is already at epoch #{journal.epoch}"
      {:reply, {:error, %FencedOutError{run_id: header.run_id, epoch: next, reason: reason}}, runs}
    end
  end

  def handle_call({:record, run_id, epoch, call}, _from, runs) do
    with {:ok, {journal, indexes}} <- owned(runs, run_id, epoch),
         :ok <- check_new(journal, indexes, call) do
      run = {%{journal | calls: [call | journal.calls]}, MapSet.put(indexes, call.call_index)}
      {:reply, :ok, Map.put(runs, run_id, run)}
    else
      error -> {:reply, error, runs}
    end
  end

  def handle_call({:complete, run_id, epoch, json}, _from, runs) do
    case owned(runs, run_id, epoch) do
      {:ok, {journal, indexes}} ->
        {:reply, :ok, Map.put(runs, run_id, {%{journal | result_json: json}, indexes})}

      error ->
        {:reply, error, runs}
    end
  end

  def handle_call({:read, run_id}, _from, runs) do
    case runs do
      %{^run_id => {journal, _indexes}} -> {:reply, {:ok, in_order(journal)}, runs}
      _none -> {:reply, {:ok, nil}, runs}
    end
  end

  def handle_call({:list, prefix}, _from, runs) do
    {:reply, {:ok, for({run_id, _run} <- runs, String.starts_with?(run_id, prefix), do: run_id)}, runs}
  end

  def handle_call({:delete, run_id}, _from, runs) do
    case runs do
      %{^run_id => {%{result_json: nil}, _indexes}} ->
        message = "Program run #{run_id} has not finished; abandon it before deleting it"
        {:reply, {:error, %JournalError{message: message}}, runs}

      _finished_or_none ->
        {:reply, {:ok, is_map_key(runs, run_id)}, Map.delete(runs, run_id)}
    end
  end

  def handle_call({:delete_finished, prefix, ms}, _from, runs) do
    deleted =
      for {run_id, {journal, _indexes}} <- runs,
          String.starts_with?(run_id, prefix) and journal.result_json != nil and journal.header.started_at_ms < ms,
          do: run_id

    {:reply, {:ok, deleted}, Map.drop(runs, deleted)}
  end

  defp in_order(journal), do: %{journal | calls: Enum.reverse(journal.calls)}

  defp owned(runs, run_id, epoch) do
    case runs do
      %{^run_id => {%{epoch: ^epoch, result_json: nil}, _indexes} = run} ->
        {:ok, run}

      %{^run_id => {journal, _indexes}} ->
        reason = if journal.result_json, do: "the run has finished", else: "the run is at epoch #{journal.epoch}"
        {:error, %FencedOutError{run_id: run_id, epoch: epoch, reason: reason}}

      _none ->
        {:error, %JournalError{message: "Program run #{run_id} was never claimed"}}
    end
  end

  # Delivery indexes come in order, so one that isn't past the latest is a repeat.
  defp check_new(journal, indexes, call) do
    latest = List.first(journal.calls)

    if (latest && latest.delivery_index >= call.delivery_index) || MapSet.member?(indexes, call.call_index) do
      message =
        "Program run #{journal.header.run_id} already has a record with delivery index #{call.delivery_index} " <>
          "or call index #{call.call_index}"

      {:error, %JournalError{message: message}}
    else
      :ok
    end
  end
end
