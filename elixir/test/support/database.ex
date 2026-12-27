defmodule Codemode.Test.Database do
  @moduledoc "The PostgreSQL of docker-compose.yml, with tables of its own for each test."
  import ExUnit.Callbacks

  alias Codemode.Durable.Postgres

  @options [
    hostname: "127.0.0.1",
    port: 55_433,
    username: "codemode",
    password: "codemode",
    database: "codemode",
    pool_size: 5
  ]

  def options, do: @options

  @doc "Connects, and creates tables under a new prefix that go with the test: `{conn, prefix}`."
  def start(pools \\ 1) do
    prefix = "t#{System.os_time(:microsecond)}_#{System.unique_integer([:positive])}_"
    conns = for n <- 1..pools, do: start_supervised!({Postgrex, @options}, id: {prefix, n})
    :ok = Postgres.create!(hd(conns), prefix)

    on_exit(fn ->
      {:ok, conn} = Postgrex.start_link(@options)

      for table <- ~w(records runs snapshots checkpoints sessions),
          do: Postgrex.query!(conn, "DROP TABLE #{prefix}#{table}", [])

      GenServer.stop(conn)
    end)

    {conns, prefix}
  end
end
