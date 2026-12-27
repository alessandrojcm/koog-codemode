if Code.ensure_loaded?(Postgrex) do
  defmodule Codemode.Durable.Postgres do
    @moduledoc """
    The PostgreSQL tables of `Codemode.Durable.PostgresJournalStore`, `Codemode.Durable.PostgresSnapshotStore`,
    `Codemode.Session.PostgresCheckpointStore` and `Codemode.Supervision.Cluster`, named by a prefix (`codemode_` by
    default, optionally with a schema: `app.codemode_`).

    `<prefix>runs`, `<prefix>records` and `<prefix>snapshots` are the Kotlin `jdbc` module's tables, so its operator
    functions (`DurableRuns`) read these runs too. A run can only be continued by the language that started it: a
    program hash covers the tools' types, which the two describe differently. `<prefix>checkpoints` and
    `<prefix>sessions` are this library's own.

    Create them with `create!/2`, or run `ddl/1` in your migrations.
    """
    @default_prefix "codemode_"
    # PostgreSQL's identifier limit (63) minus the longest suffix, `checkpoints`.
    @prefix ~r/\A([A-Za-z_][A-Za-z0-9_]{0,62}\.)?([A-Za-z_][A-Za-z0-9_]{0,51})?\z/

    @doc "The default prefix."
    def default_prefix, do: @default_prefix

    @doc "Returns `prefix`, or raises `ArgumentError` if it isn't a plain identifier, so that it can't inject SQL."
    @spec validate_prefix!(String.t()) :: String.t()
    def validate_prefix!(prefix) do
      if prefix =~ @prefix,
        do: prefix,
        else: raise(ArgumentError, "table prefix #{inspect(prefix)} must be [schema.]prefix, of plain identifiers")
    end

    @doc "The statements that create the tables, each idempotent."
    @spec ddl(String.t()) :: [String.t()]
    def ddl(prefix \\ @default_prefix) do
      validate_prefix!(prefix)

      [
        """
        CREATE TABLE IF NOT EXISTS #{prefix}runs (
          run_id TEXT PRIMARY KEY,
          program_hash TEXT NOT NULL,
          seed BIGINT NOT NULL,
          start_epoch_ms BIGINT NOT NULL,
          epoch BIGINT NOT NULL,
          output TEXT,
          code_mode_tool TEXT
        )
        """,
        "ALTER TABLE #{prefix}runs ADD COLUMN IF NOT EXISTS code_mode_tool TEXT",
        """
        CREATE TABLE IF NOT EXISTS #{prefix}records (
          run_id TEXT NOT NULL REFERENCES #{prefix}runs (run_id) ON DELETE CASCADE,
          seq BIGINT NOT NULL,
          call_id BIGINT NOT NULL,
          tool TEXT NOT NULL,
          args_json TEXT NOT NULL,
          outcome TEXT NOT NULL CHECK (outcome IN ('success', 'failure')),
          result TEXT NOT NULL,
          PRIMARY KEY (run_id, seq),
          UNIQUE (run_id, call_id)
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS #{prefix}snapshots (
          run_id TEXT NOT NULL,
          build TEXT NOT NULL,
          delivered BIGINT NOT NULL,
          bytes BYTEA NOT NULL,
          PRIMARY KEY (run_id, build)
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS #{prefix}checkpoints (
          session_id TEXT PRIMARY KEY,
          epoch BIGINT NOT NULL,
          messages TEXT
        )
        """,
        """
        CREATE TABLE IF NOT EXISTS #{prefix}sessions (
          session_id TEXT PRIMARY KEY,
          agent TEXT NOT NULL,
          input TEXT NOT NULL,
          status TEXT NOT NULL DEFAULT 'running' CHECK (status IN ('running', 'completed', 'failed')),
          attempt BIGINT NOT NULL DEFAULT 0,
          node TEXT,
          lease_until TIMESTAMPTZ,
          output TEXT,
          failure TEXT
        )
        """
      ]
    end

    @doc "Creates the tables if they don't exist. Safe on every startup, and from several nodes at once."
    @spec create!(Postgrex.conn(), String.t()) :: :ok
    def create!(conn, prefix \\ @default_prefix) do
      statements = ddl(prefix)

      {:ok, :ok} =
        Postgrex.transaction(conn, fn conn ->
          # The Kotlin module's lock, since it creates the same tables.
          Postgrex.query!(conn, "SELECT pg_advisory_xact_lock(hashtext($1))", ["koog-codemode-schema:#{prefix}"])
          Enum.each(statements, &Postgrex.query!(conn, &1, []))
        end)

      :ok
    end
  end
end
