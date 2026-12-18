-- The tables of koog-codemode-jdbc's JdbcJournalStore and JdbcSnapshotStore for PostgreSQL, with the default table
-- prefix `codemode_`. For another prefix, replace `codemode_` throughout, or generate the statements with
-- JdbcSchema.ddl(prefix). JdbcSchema.create runs the same statements, so tests keep this file in sync with it.
--
-- The stores set READ COMMITTED for their own transactions and fence owners with row locks on codemode_runs, so the
-- database's default isolation level doesn't matter. Keep synchronous_commit on (the default) for these tables:
-- a journal append must be durable when it returns.

CREATE TABLE IF NOT EXISTS codemode_runs (
    run_id TEXT PRIMARY KEY,
    program_hash TEXT NOT NULL,
    seed BIGINT NOT NULL,
    start_epoch_ms BIGINT NOT NULL,
    epoch BIGINT NOT NULL,
    output TEXT,
    code_mode_tool TEXT
);

-- Runs tables created before headers named the code-mode tool.
ALTER TABLE codemode_runs ADD COLUMN IF NOT EXISTS code_mode_tool TEXT;

CREATE TABLE IF NOT EXISTS codemode_records (
    run_id TEXT NOT NULL REFERENCES codemode_runs (run_id) ON DELETE CASCADE,
    seq BIGINT NOT NULL,
    call_id BIGINT NOT NULL,
    tool TEXT NOT NULL,
    args_json TEXT NOT NULL,
    outcome TEXT NOT NULL CHECK (outcome IN ('success', 'failure')),
    result TEXT NOT NULL,
    PRIMARY KEY (run_id, seq),
    UNIQUE (run_id, call_id)
);

CREATE TABLE IF NOT EXISTS codemode_snapshots (
    run_id TEXT NOT NULL,
    build TEXT NOT NULL,
    delivered BIGINT NOT NULL,
    bytes BYTEA NOT NULL,
    PRIMARY KEY (run_id, build)
);
