defmodule Codemode.Examples.RedisJournalStore do
  @moduledoc """
  A `Codemode.Durable.JournalStore` in Redis 7.2 or later, standalone or a primary; see `Codemode.Examples.Redis`.

  Run Redis with `maxmemory-policy noeviction`: an evicted run would lose its records and reset its epoch. By default a
  write returns once Redis replies: when it is in the primary's memory, and with `appendonly yes` and `appendfsync always`
  on its disk. The option `:durability` waits for more:

  - `{:fsynced, replicas}`: on the primary's disk and that many replicas' (`WAITAOF`).
  - `{:replicated, replicas}`: received by that many replicas (`WAIT`).

  A wait that falls short after `:wait_timeout` milliseconds (5000) is an error, though the write stands and may survive.
  So is a connection lost before the reply: the run then stops, and its recovery finds what the journal has.
  """
  @behaviour Codemode.Durable.JournalStore

  alias Codemode.Durable.Journal
  alias Codemode.Durable.Journal.{Header, RecordedCall}
  alias Codemode.Examples.Redis
  alias Codemode.{FencedOutError, JournalError}

  @enforce_keys [:conn, :prefix, :durability, :wait_timeout]
  defstruct [:conn, :prefix, :durability, :wait_timeout]

  @type t :: %__MODULE__{
          conn: Redix.connection(),
          prefix: String.t(),
          durability: nil | {:fsynced | :replicated, non_neg_integer()},
          wait_timeout: pos_integer()
        }

  @doc "The store over `conn`, a `Redix` connection. Options: `:prefix`, `:durability` and `:wait_timeout`."
  @spec new(Redix.connection(), keyword()) :: t()
  def new(conn, opts \\ []) do
    %__MODULE__{
      conn: conn,
      prefix: Redis.validate_prefix!(opts),
      durability: opts[:durability],
      wait_timeout: Keyword.get(opts, :wait_timeout, 5_000)
    }
  end

  @impl true
  def claim(store, header, epoch) do
    args = [header.program_hash, header.random_seed, header.started_at_ms, epoch || "", header.code_mode_tool || ""]

    case write(store, :claim, header.run_id, ["run", "records"], args) do
      {:ok, ["ok" | journal]} ->
        {:ok, journal(header.run_id, journal)}

      {:ok, ["fenced", current]} ->
        reason = "the run is already at epoch #{current}"
        {:error, %FencedOutError{run_id: header.run_id, epoch: epoch, reason: reason}}

      {:error, error} ->
        {:error, error}
    end
  end

  @impl true
  def record_call(store, run_id, epoch, %RecordedCall{} = call) do
    args = [epoch, call.delivery_index, call.call_index, encode(call)]

    case write(store, :record_call, run_id, ["run", "records", "index"], args) do
      {:ok, ["duplicate-" <> _which]} ->
        message =
          "Program run #{run_id} already has a record with delivery index #{call.delivery_index} " <>
            "or call index #{call.call_index}"

        {:error, %JournalError{message: message}}

      result ->
        written(result, run_id, epoch)
    end
  end

  @impl true
  def complete(store, run_id, epoch, result_json),
    do: store |> write(:complete, run_id, ["run"], [epoch, result_json]) |> written(run_id, epoch)

  @impl true
  def read(store, run_id) do
    case Redis.run(store.conn, :read, keys(store, run_id, ["run", "records"]), []) do
      {:ok, ["ok" | journal], nil} -> {:ok, journal(run_id, journal)}
      {:ok, ["missing"], nil} -> {:ok, nil}
      {:error, error} -> {:error, error}
    end
  end

  # Walks every key of the database: for operators, not for a hot path.
  @impl true
  def list_run_ids(store, prefix), do: scan(store, Redis.pattern(store.prefix, prefix), "0", MapSet.new())

  # `SCAN` may give a key more than once.
  defp scan(store, pattern, cursor, found) do
    with {:ok, [next, keys]} <- Redix.command(store.conn, ["SCAN", cursor, "MATCH", pattern, "COUNT", 1000]) do
      found = Enum.into(keys, found, &Redis.run_id(store.prefix, &1))
      if next == "0", do: {:ok, MapSet.to_list(found)}, else: scan(store, pattern, next, found)
    end
  end

  @impl true
  def delete(store, run_id) do
    case delete_started_before(store, run_id, "") do
      {:ok, ["ok"]} ->
        {:ok, true}

      {:ok, ["missing"]} ->
        {:ok, false}

      {:ok, ["running"]} ->
        {:error, %JournalError{message: "Program run #{run_id} has not finished; abandon it before deleting it"}}

      {:error, error} ->
        {:error, error}
    end
  end

  @impl true
  def delete_finished_before(store, prefix, started_before_ms) do
    with {:ok, run_ids} <- list_run_ids(store, prefix), do: delete_all(store, run_ids, started_before_ms, [])
  end

  defp delete_all(_store, [], _ms, deleted), do: {:ok, deleted}

  defp delete_all(store, [run_id | rest], ms, deleted) do
    case delete_started_before(store, run_id, ms) do
      {:ok, ["ok"]} -> delete_all(store, rest, ms, [run_id | deleted])
      {:ok, _kept} -> delete_all(store, rest, ms, deleted)
      {:error, error} -> {:error, error}
    end
  end

  defp delete_started_before(store, run_id, ms), do: write(store, :delete, run_id, ["run", "records", "index"], [ms])

  defp keys(store, run_id, names), do: Enum.map(names, &Redis.key(store.prefix, run_id, &1))

  defp write(store, script, run_id, names, args) do
    case Redis.run(store.conn, script, keys(store, run_id, names), args, wait(store)) do
      {:ok, ["ok" | _rest] = reply, waited} ->
        if durable?(store.durability, waited), do: {:ok, reply}, else: short(waited)

      {:ok, reply, _waited} ->
        {:ok, reply}

      {:error, error} ->
        {:error, error}
    end
  end

  defp wait(%{durability: nil}), do: nil
  defp wait(%{durability: {:fsynced, replicas}} = store), do: ["WAITAOF", 1, replicas, store.wait_timeout]
  defp wait(%{durability: {:replicated, replicas}} = store), do: ["WAIT", replicas, store.wait_timeout]

  defp durable?(nil, nil), do: true
  defp durable?({:fsynced, replicas}, [primary, reached]), do: primary >= 1 and reached >= replicas
  defp durable?({:replicated, replicas}, reached) when is_integer(reached), do: reached >= replicas
  defp durable?(_durability, _error), do: false

  defp short(waited),
    do: {:error, %JournalError{message: "Redis wrote it, but it isn't as durable as asked: #{inspect(waited)}"}}

  defp written({:ok, ["ok"]}, _run_id, _epoch), do: :ok
  defp written({:error, error}, _run_id, _epoch), do: {:error, error}

  defp written({:ok, ["missing"]}, run_id, _epoch),
    do: {:error, %JournalError{message: "Program run #{run_id} was never claimed"}}

  defp written({:ok, ["finished"]}, run_id, epoch),
    do: {:error, %FencedOutError{run_id: run_id, epoch: epoch, reason: "the run has finished"}}

  defp written({:ok, ["fenced", current]}, run_id, epoch),
    do: {:error, %FencedOutError{run_id: run_id, epoch: epoch, reason: "the run is at epoch #{current}"}}

  defp journal(run_id, [program_hash, seed, started_at_ms, epoch, finished, output, code_mode_tool | records]) do
    %Journal{
      header: %Header{
        run_id: run_id,
        program_hash: program_hash,
        random_seed: String.to_integer(seed),
        started_at_ms: String.to_integer(started_at_ms),
        code_mode_tool: if(code_mode_tool != "", do: code_mode_tool)
      },
      epoch: String.to_integer(epoch),
      calls: Enum.map(records, &decode/1),
      result_json: if(finished == "1", do: output)
    }
  end

  # The arguments and the result are strings in the record, to read back exactly as written.
  defp encode(call) do
    {outcome, text} =
      case call.result do
        {:ok, json} -> {:success, json}
        {:error, message} -> {:failure, message}
      end

    JSON.encode!(%{
      :seq => call.delivery_index,
      :callId => call.call_index,
      :tool => call.tool,
      :args => call.args_json,
      outcome => text
    })
  end

  defp decode(record) do
    record = JSON.decode!(record)

    result =
      case record do
        %{"success" => json} -> {:ok, json}
        %{"failure" => message} -> {:error, message}
      end

    %RecordedCall{
      call_index: record["callId"],
      delivery_index: record["seq"],
      tool: record["tool"],
      args_json: record["args"],
      result: result
    }
  end
end
