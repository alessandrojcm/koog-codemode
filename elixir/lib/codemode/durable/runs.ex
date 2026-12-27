defmodule Codemode.Durable.Runs do
  @moduledoc """
  Lists, abandons and deletes durable runs: what an operator does once a supervisor has given up on a session, and what
  keeps the journal from growing forever. Every function takes the `Codemode.Durable` the runs were made with.

  A run id is `run_id/2` of its session and code-mode call. Abandon or delete a run only once its supervisor has stopped
  running the session: an owner still running a deleted run could write to a new one under the same id.
  """
  alias Codemode.Durable.{Journal, JournalStore, SnapshotStore}
  alias Codemode.{Durable, FencedOutError, JournalError, Result}

  @abandon_reason "The program run could not be recovered and was abandoned before it finished. Write a new program for " <>
                    "what is left to do."
  @abandon_tries 3

  @doc "The id of the run of code-mode call `call_id` in session `session_id`."
  @spec run_id(String.t(), String.t()) :: String.t()
  def run_id(session_id, call_id), do: run_id_prefix(session_id) <> call_id

  @doc "What the ids of a session's runs, and of no other's, start with: the session id with `\\` and `:` escaped."
  @spec run_id_prefix(String.t()) :: String.t()
  def run_id_prefix(session_id),
    do: (session_id |> String.replace("\\", "\\\\") |> String.replace(":", "\\:")) <> ":"

  @doc "The session's journals, by run id. `result/1` reads how one ended."
  @spec list(Durable.t(), String.t()) :: {:ok, [Journal.t()]} | {:error, Exception.t()}
  def list(durable, session_id) do
    with {:ok, run_ids} <- JournalStore.list_run_ids(durable.journal, run_id_prefix(session_id)) do
      run_ids |> Enum.sort() |> read_all(durable, [])
    end
  end

  defp read_all([], _durable, journals), do: {:ok, Enum.reverse(journals)}

  defp read_all([run_id | rest], durable, journals) do
    case JournalStore.read(durable.journal, run_id) do
      {:ok, nil} -> read_all(rest, durable, journals)
      {:ok, journal} -> read_all(rest, durable, [journal | journals])
      {:error, error} -> {:error, error}
    end
  end

  @doc "How the run ended, or `nil` if it hasn't."
  @spec result(Journal.t()) :: Result.t() | nil
  def result(%Journal{result_json: nil}), do: nil
  def result(%Journal{result_json: json}), do: Result.from_json!(json)

  @doc "Whether the run was abandoned."
  @spec abandoned?(Journal.t()) :: boolean()
  def abandoned?(journal), do: match?(%Result.Failure{kind: "Abandoned"}, result(journal))

  @doc """
  Ends an unfinished run: fences out any owner, and records a failure of kind `Abandoned` with `reason` and the calls the
  journal holds. The session's next attempt gets that failure instead of replaying the program, and its LLM can write a
  new one for what is left.

  `{:ok, true}` if it did, `{:ok, false}` if the run had finished, and a `Codemode.JournalError` if it was never claimed.
  It doesn't help with `Codemode.ProgramMismatchError`: delete that run, or use a new session.
  """
  @spec abandon(Durable.t(), String.t(), String.t()) :: {:ok, boolean()} | {:error, Exception.t()}
  def abandon(durable, run_id, reason \\ @abandon_reason), do: abandon(durable, run_id, reason, @abandon_tries)

  defp abandon(_durable, run_id, _reason, 0) do
    message = "Program run #{run_id} was claimed by someone else each time it was abandoned; stop its supervisor first"
    {:error, %JournalError{message: message}}
  end

  defp abandon(durable, run_id, reason, tries) do
    with {:ok, %Journal{result_json: nil} = current} <- JournalStore.read(durable.journal, run_id),
         {:ok, owned} <- JournalStore.claim(durable.journal, current.header, nil) do
      case abandon_owned(durable, current, owned, reason) do
        {:error, %FencedOutError{}} -> abandon(durable, run_id, reason, tries - 1)
        result -> result
      end
    else
      {:ok, nil} -> {:error, %JournalError{message: "Program run #{run_id} was never claimed"}}
      {:ok, %Journal{}} -> {:ok, false}
      {:error, error} -> {:error, error}
    end
  end

  defp abandon_owned(_durable, _current, %Journal{result_json: json}, _reason) when json != nil, do: {:ok, false}

  # Deleted since it was read, and started again by someone else: not the run to abandon.
  defp abandon_owned(_durable, current, owned, _reason) when owned.header != current.header, do: {:ok, false}

  # Epochs only rise while a journal lives, so this claim created the journal: the run finished and was deleted since it
  # was read. Leave none behind.
  defp abandon_owned(durable, current, owned, reason) when owned.epoch <= current.epoch do
    with :ok <- finish(durable, owned, reason),
         {:ok, _deleted} <- JournalStore.delete(durable.journal, owned.header.run_id),
         do: {:ok, false}
  end

  defp abandon_owned(durable, _current, owned, reason) do
    with :ok <- finish(durable, owned, reason),
         :ok <- delete_snapshots(durable, [owned.header.run_id]),
         do: {:ok, true}
  end

  defp finish(durable, journal, reason) do
    calls = Enum.map(journal.calls, &Result.Call.new(&1.tool, &1.args_json, &1.result))
    failure = %Result.Failure{kind: "Abandoned", message: reason, calls: calls}
    JournalStore.complete(durable.journal, journal.header.run_id, journal.epoch, Result.to_json(failure))
  end

  @doc """
  Deletes a finished run's journal and snapshots: `{:ok, true}`, or `{:ok, false}` if it has no journal. Running the
  session again then runs the program from the start, with new call keys.
  """
  @spec delete(Durable.t(), String.t()) :: {:ok, boolean()} | {:error, Exception.t()}
  def delete(durable, run_id) do
    with {:ok, deleted} <- JournalStore.delete(durable.journal, run_id),
         :ok <- delete_snapshots(durable, [run_id]),
         do: {:ok, deleted}
  end

  @doc """
  Deletes every finished run that started before `started_before`, of one session if `:session_id` is given. Returns the
  ids of the runs it deleted.
  """
  @spec delete_finished_before(Durable.t(), DateTime.t(), keyword()) :: {:ok, [String.t()]} | {:error, Exception.t()}
  def delete_finished_before(durable, %DateTime{} = started_before, opts \\ []) do
    session_id = Keyword.validate!(opts, [:session_id])[:session_id]
    prefix = if session_id, do: run_id_prefix(session_id), else: ""
    ms = DateTime.to_unix(started_before, :millisecond)

    with {:ok, run_ids} <- JournalStore.delete_finished_before(durable.journal, prefix, ms),
         :ok <- delete_snapshots(durable, run_ids),
         do: {:ok, run_ids}
  end

  defp delete_snapshots(%{snapshots: nil}, _run_ids), do: :ok

  defp delete_snapshots(%{snapshots: store}, run_ids) do
    Enum.reduce_while(run_ids, :ok, fn run_id, :ok ->
      case SnapshotStore.delete(store, run_id) do
        :ok -> {:cont, :ok}
        {:error, error} -> {:halt, {:error, error}}
      end
    end)
  end
end
