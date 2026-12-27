defmodule Codemode.Examples.Redis do
  @moduledoc """
  The keys and scripts of `Codemode.Examples.RedisJournalStore` and `Codemode.Examples.RedisSnapshotStore`: an example of
  keeping durable runs in a storage of your own.

  Each run has a hash `<prefix>{<run id>}:run` with its header, epoch and output, a list `:records` of its calls as JSON,
  a hash `:index` that makes both their indexes unique, and a hash `:snapshots`. The braces keep a run's keys in one hash
  slot, so the run id's own are escaped.

  These, and the Lua scripts, are the Kotlin example's (`kotlin/examples/journal-redis`), whose README describes them.
  Redis runs a script atomically, so the check of a run's epoch and the write it guards can't be separated.
  """

  @sources Path.expand(
             "../../../kotlin/examples/journal-redis/src/main/resources/dev/alessandrojcm/codemode/redis",
             __DIR__
           )

  @scripts Map.new(
             [
               claim: "claim",
               read: "read",
               record_call: "record-call",
               complete: "complete",
               delete: "delete",
               snapshot_put: "snapshot-put"
             ],
             fn {name, file} ->
               path = Path.join(@sources, file <> ".lua")
               @external_resource path
               source = File.read!(path)
               {name, {source, Base.encode16(:crypto.hash(:sha, source), case: :lower)}}
             end
           )

  @default_prefix "codemode:"

  @doc "Validates the stores' `:prefix`."
  def validate_prefix!(opts) do
    prefix = Keyword.get(opts, :prefix, @default_prefix)
    if String.contains?(prefix, ["{", "}"]), do: raise(ArgumentError, "a key prefix can't have braces")
    prefix
  end

  @doc "The key `name` of a run."
  def key(prefix, run_id, name), do: "#{prefix}{#{escape(run_id)}}:#{name}"

  @doc "A `SCAN` pattern for the `:run` keys of the runs whose id starts with `run_id_prefix`."
  def pattern(prefix, run_id_prefix), do: "#{glob(prefix)}{#{glob(escape(run_id_prefix))}*}:run"

  @doc "The run id in a `:run` key."
  def run_id(prefix, key) do
    start = byte_size(prefix) + 1

    key
    |> binary_part(start, byte_size(key) - start - byte_size("}:run"))
    |> String.replace("%7D", "}")
    |> String.replace("%7B", "{")
    |> String.replace("%25", "%")
  end

  defp escape(run_id),
    do: run_id |> String.replace("%", "%25") |> String.replace("{", "%7B") |> String.replace("}", "%7D")

  defp glob(text), do: String.replace(text, ["\\", "*", "?", "[", "]", "^"], &"\\#{&1}")

  @doc """
  Runs a script by its digest, or in full if the server doesn't have it: after a restart, say. `EVALSHA` fails before it
  runs anything, so a script never runs twice.

  `wait` is a command that waits until the write is as durable as asked, such as `WAITAOF`, or `nil`. It is for the
  writes of its own connection, so it goes in the script's pipeline. Returns `{:ok, reply, waited}`.
  """
  def run(conn, script, keys, args, wait \\ nil) do
    {source, sha} = @scripts[script]
    rest = [length(keys) | keys] ++ args

    case pipeline(conn, ["EVALSHA", sha | rest], wait) do
      {:ok, [%Redix.Error{message: "NOSCRIPT" <> _rest} | _waited]} ->
        conn |> pipeline(["EVAL", source | rest], wait) |> result()

      other ->
        result(other)
    end
  end

  defp pipeline(conn, command, nil), do: Redix.pipeline(conn, [command])
  defp pipeline(conn, command, wait), do: Redix.pipeline(conn, [command, wait])

  defp result({:ok, [%Redix.Error{} = error | _waited]}), do: {:error, error}
  defp result({:ok, [reply]}), do: {:ok, reply, nil}
  defp result({:ok, [reply, waited]}), do: {:ok, reply, waited}
  defp result({:error, error}), do: {:error, error}
end
