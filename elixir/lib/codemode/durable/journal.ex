defmodule Codemode.Durable.Journal do
  @moduledoc """
  The journal in PostgreSQL: the SQL of the Kotlin `JdbcJournalStore`. Every write to a run is conditional on its
  epoch, so once a run has a new owner the old one can change nothing, whether or not it knows.
  """
  alias Codemode.Durable.DB

  @doc "Creates the run at epoch 0, which nobody owns yet."
  def create(run_id, code, tools, opts) do
    bindings = opts[:bindings] && JSON.encode!(opts[:bindings])
    <<_::1, seed::63>> = :crypto.strong_rand_bytes(8)

    %{num_rows: created} =
      Postgrex.query!(
        DB,
        """
        INSERT INTO codemode_ex_runs
          (run_id, program, tools, bindings_json, snapshot_every, seed, start_epoch_ms, epoch, owner)
        VALUES ($1, $2, $3, $4, $5, $6, $7, 0, $8)
        ON CONFLICT (run_id) DO NOTHING
        """,
        [run_id, code, to_string(tools), bindings, opts[:snapshot_every], seed, System.system_time(:millisecond), me()]
      )

    if created == 1 do
      :created
    else
      %{rows: [[program, tools_name, bindings_json]]} =
        Postgrex.query!(DB, "SELECT program, tools, bindings_json FROM codemode_ex_runs WHERE run_id = $1", [run_id])

      if {program, tools_name, bindings_json} == {code, to_string(tools), bindings}, do: :exists, else: :mismatch
    end
  end

  @doc """
  Takes the run at the next epoch, for this node: if it is this node's already (its process was restarted), or if its
  epoch is still `from`. Two nodes that both want a dead node's run read the same epoch, and one of them gets it.
  """
  def claim(run_id, from) do
    {:ok, claimed} =
      Postgrex.transaction(DB, fn conn ->
        %{rows: rows} =
          Postgrex.query!(
            conn,
            """
            UPDATE codemode_ex_runs SET epoch = epoch + 1, owner = $2
            WHERE run_id = $1 AND output IS NULL AND (owner = $2 OR epoch = $3)
            RETURNING program, tools, bindings_json, snapshot_every, seed, start_epoch_ms, epoch
            """,
            [run_id, me(), from]
          )

        with [[program, tools, bindings_json, snapshot_every, seed, start_epoch_ms, epoch]] <- rows do
          %{rows: records} =
            Postgrex.query!(
              conn,
              "SELECT call_id, seq, tool, args_json, outcome, result FROM codemode_ex_records WHERE run_id = $1",
              [run_id]
            )

          %{
            run_id: run_id,
            program: program,
            # Not `to_existing_atom`: a node that never ran it may not have loaded the module yet.
            tools: String.to_atom(tools),
            bindings_json: bindings_json,
            snapshot_every: snapshot_every,
            seed: seed,
            start_epoch_ms: start_epoch_ms,
            epoch: epoch,
            records:
              Map.new(records, fn [call_id, seq, tool, args_json, outcome, result] ->
                {call_id, %{seq: seq, tool: tool, args_json: args_json, result: decode(outcome, result)}}
              end)
          }
        end
      end)

    if claimed == [], do: :not_claimed, else: {:ok, claimed}
  end

  @doc "Appends a call's result, or `:fenced` if the run has another owner by now."
  def record(run_id, epoch, call_id, seq, tool, args_json, {outcome, result}) do
    %{num_rows: inserted} =
      Postgrex.query!(
        DB,
        """
        WITH owner AS (
          SELECT run_id FROM codemode_ex_runs WHERE run_id = $1 AND epoch = $2 AND output IS NULL FOR UPDATE
        )
        INSERT INTO codemode_ex_records (run_id, epoch, call_id, seq, tool, args_json, outcome, result, owner)
        SELECT run_id, $2, $3, $4, $5, $6, $7, $8, $9 FROM owner
        """,
        [run_id, epoch, call_id, seq, tool, args_json, to_string(outcome), encode(outcome, result), me()]
      )

    if inserted == 1, do: :ok, else: :fenced
  end

  @doc "Records how the run ended, or `:fenced`."
  def complete(run_id, epoch, output, started_from) do
    json =
      case output do
        {:ok, value_json} -> ~s({"value":#{value_json}})
        {:error, {kind, message}} -> JSON.encode!(%{error: [kind, message]})
      end

    %{num_rows: updated} =
      Postgrex.query!(
        DB,
        "UPDATE codemode_ex_runs SET output = $3, started_from = $4 WHERE run_id = $1 AND epoch = $2 AND output IS NULL",
        [run_id, epoch, json, inspect(started_from)]
      )

    if updated == 1, do: :ok, else: :fenced
  end

  def output(run_id) do
    case Postgrex.query!(DB, "SELECT output FROM codemode_ex_runs WHERE run_id = $1", [run_id]).rows do
      [[nil]] ->
        nil

      [] ->
        {:error, :not_found}

      [[json]] ->
        case JSON.decode!(json) do
          %{"value" => value} -> {:ok, value}
          %{"error" => [kind, message]} -> {:error, {kind, message}}
        end
    end
  end

  @doc "Unfinished runs with their owner and epoch."
  def unfinished do
    %{rows: rows} = Postgrex.query!(DB, "SELECT run_id, owner, epoch FROM codemode_ex_runs WHERE output IS NULL", [])
    rows
  end

  @doc "Keeps the snapshot with the most results. Needs no fencing: every result it covers is journaled."
  def put_snapshot(run_id, build, delivered, bytes) do
    Postgrex.query!(
      DB,
      """
      INSERT INTO codemode_ex_snapshots AS s (run_id, build, delivered, bytes) VALUES ($1, $2, $3, $4)
      ON CONFLICT (run_id, build) DO UPDATE SET delivered = EXCLUDED.delivered, bytes = EXCLUDED.bytes
      WHERE s.delivered < EXCLUDED.delivered
      """,
      [run_id, build, delivered, bytes]
    )

    :ok
  end

  def snapshot(run_id, build) do
    sql = "SELECT delivered, bytes FROM codemode_ex_snapshots WHERE run_id = $1 AND build = $2"

    case Postgrex.query!(DB, sql, [run_id, build]).rows do
      [[delivered, bytes]] -> {delivered, bytes}
      [] -> nil
    end
  end

  # A failure's message may hold NUL, which TEXT can't: as a JSON string it is escaped.
  defp encode(:ok, json), do: json
  defp encode(:error, message), do: JSON.encode!(message)

  defp decode("ok", json), do: {:ok, json}
  defp decode("error", json), do: {:error, JSON.decode!(json)}

  defp me, do: to_string(node())
end
