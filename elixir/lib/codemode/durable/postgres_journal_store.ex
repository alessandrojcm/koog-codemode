if Code.ensure_loaded?(Postgrex) do
  defmodule Codemode.Durable.PostgresJournalStore do
    @moduledoc """
    A `Codemode.Durable.JournalStore` in PostgreSQL, shared by every node that uses the same database and prefix. See
    `Codemode.Durable.Postgres` for the tables.

    A run's epoch lives in its `runs` row, and every write locks that row: a write that waits behind another node's
    claim sees the new epoch and writes nothing. A write is as durable as the server's `synchronous_commit` makes a
    commit; don't turn that off. If the connection fails after a commit, the write is reported as failed though it
    happened; the run then stops, and its recovery finds the call in the journal.
    """
    @behaviour Codemode.Durable.JournalStore

    alias Codemode.Durable.{Journal, Postgres}
    alias Codemode.Durable.Journal.{Header, RecordedCall}
    alias Codemode.{FencedOutError, JournalError}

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
    def claim(store, header, epoch) do
      transaction(store, fn conn ->
        if upsert(conn, store, header, epoch) == 1 do
          read!(conn, store, header.run_id)
        else
          {current, _finished} = state(conn, store, header.run_id) || {0, false}
          reason = "the run is already at epoch #{current}"
          Postgrex.rollback(conn, %FencedOutError{run_id: header.run_id, epoch: epoch, reason: reason})
        end
      end)
    end

    defp upsert(_conn, _store, _header, epoch) when is_integer(epoch) and epoch < 1, do: 0

    defp upsert(conn, store, header, epoch) do
      on_conflict =
        if epoch,
          do: "SET epoch = EXCLUDED.epoch WHERE r.epoch < EXCLUDED.epoch",
          else: "SET epoch = r.epoch + 1"

      sql = """
      INSERT INTO #{store.prefix}runs AS r (run_id, program_hash, seed, start_epoch_ms, code_mode_tool, epoch)
      VALUES ($1, $2, $3, $4, $5, $6)
      ON CONFLICT (run_id) DO UPDATE #{on_conflict}
      """

      params = [
        header.run_id,
        header.program_hash,
        header.random_seed,
        header.started_at_ms,
        header.code_mode_tool,
        epoch || 1
      ]

      Postgrex.query!(conn, sql, params).num_rows
    end

    @impl true
    def record_call(store, run_id, epoch, %RecordedCall{} = call) do
      sql = """
      WITH owner AS (
        SELECT run_id FROM #{store.prefix}runs WHERE run_id = $1 AND epoch = $2 AND output IS NULL FOR UPDATE
      )
      INSERT INTO #{store.prefix}records (run_id, seq, call_id, tool, args_json, outcome, result)
      SELECT run_id, $3, $4, $5, $6, $7, $8 FROM owner
      """

      {outcome, result} = encode(call.result)
      params = [run_id, epoch, call.delivery_index, call.call_index, call.tool, call.args_json, outcome, result]

      case Postgrex.query(store.conn, sql, params) do
        {:error, %Postgrex.Error{postgres: %{code: :unique_violation}}} ->
          message =
            "Program run #{run_id} already has a record with delivery index #{call.delivery_index} " <>
              "or call index #{call.call_index}"

          {:error, %JournalError{message: message}}

        result ->
          written(result, store, run_id, epoch)
      end
    end

    @impl true
    def complete(store, run_id, epoch, result_json) do
      sql = "UPDATE #{store.prefix}runs SET output = $1 WHERE run_id = $2 AND epoch = $3 AND output IS NULL"
      store.conn |> Postgrex.query(sql, [encode_text(result_json), run_id, epoch]) |> written(store, run_id, epoch)
    end

    defp written({:ok, %{num_rows: 1}}, _store, _run_id, _epoch), do: :ok
    defp written({:error, error}, _store, _run_id, _epoch), do: {:error, error}

    # Why the conditional write matched no row.
    defp written({:ok, %{num_rows: 0}}, store, run_id, epoch) do
      case state(store.conn, store, run_id) do
        nil -> {:error, %JournalError{message: "Program run #{run_id} was never claimed"}}
        {_epoch, true} -> {:error, %FencedOutError{run_id: run_id, epoch: epoch, reason: "the run has finished"}}
        {now, false} -> {:error, %FencedOutError{run_id: run_id, epoch: epoch, reason: "the run is at epoch #{now}"}}
      end
    rescue
      error in [Postgrex.Error, DBConnection.ConnectionError] -> {:error, error}
    end

    defp state(conn, store, run_id) do
      sql = "SELECT epoch, output IS NOT NULL FROM #{store.prefix}runs WHERE run_id = $1"

      case Postgrex.query!(conn, sql, [run_id]).rows do
        [[epoch, finished]] -> {epoch, finished}
        [] -> nil
      end
    end

    @impl true
    def read(store, run_id) do
      {:ok, read!(store.conn, store, run_id)}
    rescue
      error in [Postgrex.Error, DBConnection.ConnectionError] -> {:error, error}
    end

    # In one statement, so that it is one consistent state.
    defp read!(conn, store, run_id) do
      sql = """
      SELECT r.program_hash, r.seed, r.start_epoch_ms, r.code_mode_tool, r.epoch, r.output,
             c.seq, c.call_id, c.tool, c.args_json, c.outcome, c.result
      FROM #{store.prefix}runs r LEFT JOIN #{store.prefix}records c ON c.run_id = r.run_id
      WHERE r.run_id = $1 ORDER BY c.seq
      """

      case Postgrex.query!(conn, sql, [run_id]).rows do
        [] ->
          nil

        [[hash, seed, started, tool, epoch, output | _call] | _] = rows ->
          %Journal{
            header: %Header{
              run_id: run_id,
              program_hash: hash,
              random_seed: seed,
              started_at_ms: started,
              code_mode_tool: tool
            },
            epoch: epoch,
            result_json: output && JSON.decode!(output),
            calls: for([_, _, _, _, _, _, seq | call] when seq != nil <- rows, do: recorded(seq, call))
          }
      end
    end

    defp recorded(seq, [call_id, tool, args_json, outcome, result]) do
      %RecordedCall{
        call_index: call_id,
        delivery_index: seq,
        tool: tool,
        args_json: args_json,
        result: decode(outcome, result)
      }
    end

    @impl true
    def list_run_ids(store, prefix) do
      ids(store, "SELECT run_id FROM #{store.prefix}runs WHERE starts_with(run_id, $1)", [prefix])
    end

    @impl true
    def delete(store, run_id) do
      transaction(store, fn conn ->
        sql = "DELETE FROM #{store.prefix}runs WHERE run_id = $1 AND output IS NOT NULL"

        cond do
          Postgrex.query!(conn, sql, [run_id]).num_rows == 1 ->
            true

          state(conn, store, run_id) == nil ->
            false

          true ->
            message = "Program run #{run_id} has not finished; abandon it before deleting it"
            Postgrex.rollback(conn, %JournalError{message: message})
        end
      end)
    end

    @impl true
    def delete_finished_before(store, prefix, started_before_ms) do
      sql = """
      DELETE FROM #{store.prefix}runs
      WHERE starts_with(run_id, $1) AND output IS NOT NULL AND start_epoch_ms < $2 RETURNING run_id
      """

      ids(store, sql, [prefix, started_before_ms])
    end

    defp ids(store, sql, params) do
      with {:ok, %{rows: rows}} <- Postgrex.query(store.conn, sql, params), do: {:ok, List.flatten(rows)}
    end

    defp transaction(store, fun) do
      Postgrex.transaction(store.conn, fun)
    rescue
      error in [Postgrex.Error, DBConnection.ConnectionError] -> {:error, error}
    end

    # TEXT can't hold NUL, which a message or a program's result may: as a JSON string it is escaped.
    defp encode({:ok, json}), do: {"success", json}
    defp encode({:error, message}), do: {"failure", encode_text(message)}

    defp decode("success", json), do: {:ok, json}
    defp decode("failure", text), do: {:error, JSON.decode!(text)}

    defp encode_text(text), do: JSON.encode!(text)
  end
end
