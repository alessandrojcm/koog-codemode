defmodule Codemode.Test.Redis do
  @moduledoc "The Redis of docker-compose.yml, with keys of its own for each test."
  import ExUnit.Callbacks

  @options [host: "127.0.0.1", port: 16_381]

  @doc "Connects `count` times, for keys under a new prefix that go with the test: `{conns, prefix}`."
  def start(count) do
    prefix = "t#{System.os_time(:microsecond)}-#{System.unique_integer([:positive])}:"
    conns = for n <- 1..count, do: start_supervised!({Redix, @options}, id: {prefix, n})
    on_exit(fn -> delete(prefix) end)
    {conns, prefix}
  end

  defp delete(prefix) do
    {:ok, conn} = Redix.start_link(@options)
    script = "for _, key in ipairs(redis.call('KEYS', ARGV[1])) do redis.call('DEL', key) end"
    Redix.command!(conn, ["EVAL", script, 0, prefix <> "*"])
    Redix.stop(conn)
  end
end
