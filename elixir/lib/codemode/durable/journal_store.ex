defmodule Codemode.Durable.JournalStore do
  @moduledoc """
  Where durable runs' journals live: `Codemode.Durable.InMemoryJournalStore`, `Codemode.Durable.PostgresJournalStore`,
  or your own. A store is a struct whose module has this behaviour; the functions here call it.

  A store only keeps journals and fences owners; replay and recovery are the library's. All it needs is a conditional
  write on the epoch. For each run id, until `c:delete/2`:

  - The header is written by the first claim and never changes.
  - The epoch only increases. Every claim returns one greater than any before it, so no two owners hold the same.
  - Calls are appended, never changed, and come back in delivery order. The library records delivery indexes 0, 1, 2, …;
    a store refuses a call that repeats a delivery index or a call index.
  - A finished journal takes no more writes, though a claim still raises its epoch.

  Every write is durable when its function returns, because the program gets a result only after that. Calls for one run
  may come from several nodes at once, and the store serializes them.

  Errors are `{:error, exception}`, with nothing written: `Codemode.FencedOutError` when the epoch isn't current or the
  run has finished; `Codemode.JournalError` for a run never claimed, a repeated index, or deleting an unfinished run;
  anything else is the store's own.
  """
  alias Codemode.Durable.Journal
  alias Codemode.Durable.Journal.{Header, RecordedCall}

  @type t :: struct()
  @type error :: {:error, Exception.t()}

  @doc """
  Takes ownership: creates the journal at epoch 1, or raises its epoch, keeping the stored header. An `epoch` given must
  be greater than the current one (0 for a new run). Returns the journal as it is then.
  """
  @callback claim(t(), Header.t(), epoch :: integer() | nil) :: {:ok, Journal.t()} | error()

  @doc "Appends a call, if `epoch` is current and the run hasn't finished."
  @callback record_call(t(), run_id :: String.t(), epoch :: integer(), RecordedCall.t()) :: :ok | error()

  @doc "Records the run's result and closes the journal, if `epoch` is current and the run hasn't finished."
  @callback complete(t(), run_id :: String.t(), epoch :: integer(), result_json :: String.t()) :: :ok | error()

  @doc "The journal as it is now, or `nil` if the run was never claimed."
  @callback read(t(), run_id :: String.t()) :: {:ok, Journal.t() | nil} | error()

  @doc "The ids of the runs whose id starts with `prefix`, in which no character is a wildcard."
  @callback list_run_ids(t(), prefix :: String.t()) :: {:ok, [String.t()]} | error()

  @doc "Removes a finished run's journal: `{:ok, true}`, or `{:ok, false}` if the run has none."
  @callback delete(t(), run_id :: String.t()) :: {:ok, boolean()} | error()

  @doc "Deletes the finished runs whose id starts with `prefix` and that started before `started_before_ms`."
  @callback delete_finished_before(t(), prefix :: String.t(), started_before_ms :: integer()) ::
              {:ok, [String.t()]} | error()

  @doc false
  def claim(%store{} = s, header, epoch \\ nil), do: store.claim(s, header, epoch)
  @doc false
  def record_call(%store{} = s, run_id, epoch, call), do: store.record_call(s, run_id, epoch, call)
  @doc false
  def complete(%store{} = s, run_id, epoch, result_json), do: store.complete(s, run_id, epoch, result_json)
  @doc false
  def read(%store{} = s, run_id), do: store.read(s, run_id)
  @doc false
  def list_run_ids(%store{} = s, prefix), do: store.list_run_ids(s, prefix)
  @doc false
  def delete(%store{} = s, run_id), do: store.delete(s, run_id)
  @doc false
  def delete_finished_before(%store{} = s, prefix, ms), do: store.delete_finished_before(s, prefix, ms)
end
