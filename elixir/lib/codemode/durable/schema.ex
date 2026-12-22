defmodule Codemode.Durable.Schema do
  @moduledoc false
  # Creates the tables while the supervisor starts, so that what starts after it finds them. Not a process.
  def child_spec(arg), do: %{id: __MODULE__, start: {__MODULE__, :start_link, [arg]}}

  alias Codemode.Durable.DB

  # The Kotlin adapter's tables (jdbc/JdbcSchema.kt) plus what a node needs to continue a run it has never heard of:
  # the program and its tools' module, and the node that owns it.
  @ddl [
    """
    CREATE TABLE IF NOT EXISTS codemode_ex_runs (
      run_id TEXT PRIMARY KEY,
      program TEXT NOT NULL,
      tools TEXT NOT NULL,
      bindings_json TEXT,
      snapshot_every BIGINT,
      seed BIGINT NOT NULL,
      start_epoch_ms BIGINT NOT NULL,
      epoch BIGINT NOT NULL,
      owner TEXT NOT NULL,
      started_from TEXT,
      output TEXT
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS codemode_ex_records (
      run_id TEXT NOT NULL REFERENCES codemode_ex_runs (run_id) ON DELETE CASCADE,
      seq BIGINT NOT NULL,
      call_id BIGINT NOT NULL,
      tool TEXT NOT NULL,
      args_json TEXT NOT NULL,
      outcome TEXT NOT NULL CHECK (outcome IN ('ok', 'error')),
      result TEXT NOT NULL,
      epoch BIGINT NOT NULL,
      owner TEXT NOT NULL,
      PRIMARY KEY (run_id, seq),
      UNIQUE (run_id, call_id)
    )
    """,
    """
    CREATE TABLE IF NOT EXISTS codemode_ex_snapshots (
      run_id TEXT NOT NULL REFERENCES codemode_ex_runs (run_id) ON DELETE CASCADE,
      build TEXT NOT NULL,
      delivered BIGINT NOT NULL,
      bytes BYTEA NOT NULL,
      PRIMARY KEY (run_id, build)
    )
    """
  ]

  def start_link(_) do
    {:ok, _} =
      Postgrex.transaction(DB, fn conn ->
        Postgrex.query!(conn, "SELECT pg_advisory_xact_lock(hashtext('codemode_ex_schema'))", [])
        Enum.each(@ddl, &Postgrex.query!(conn, &1, []))
      end)

    :ignore
  end
end
