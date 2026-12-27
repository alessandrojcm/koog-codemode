# koog-codemode-jdbc

A `JournalStore` and a `SnapshotStore` for durable code mode on PostgreSQL, through plain JDBC. Use them when several
nodes must share program runs: any node pointed at the same database can recover a run another node started, and the
journal fences out the node that lost it.

```kotlin
val dataSource: DataSource = HikariDataSource(config) // any pooled DataSource; bring the PostgreSQL driver
JdbcSchema.create(dataSource) // or run JdbcSchema.ddl() / schema.sql from your own migrations
val journals = JdbcJournalStore(dataSource)
val snapshots = JdbcSnapshotStore(dataSource)
```

These stores hold program runs only. Koog's `Persistence` checkpoints need a shared store too; on the same database,
use Koog's `PostgresPersistenceStorageProvider` (module `ai.koog:agents-features-sql`):

```kotlin
val checkpoints = PostgresPersistenceStorageProvider(Database.connect(dataSource)) // Exposed's Database
checkpoints.migrate() // creates agent_checkpoints
installDurableCodeMode(DurableStorage(journals, checkpoints, snapshots))
```

[`examples/journal-postgres`](../examples/journal-postgres) wires all three this way.

## Tables

`JdbcSchema.ddl(prefix)` creates three tables, named with a prefix (`codemode_` by default, optionally
schema-qualified such as `app.codemode_`):

| Table | Key | Holds |
| --- | --- | --- |
| `<prefix>runs` | `run_id` | the journal header (with the code-mode tool, `code_mode_tool`), the current epoch, the output once finished |
| `<prefix>records` | `(run_id, seq)`, unique `(run_id, call_id)` | the journal's records in delivery order |
| `<prefix>snapshots` | `(run_id, build)` | the snapshot with the most delivered results |

The same statements for the default prefix are in the classpath resource
`dev/alessandrojcm/codemode/jdbc/schema.sql`. They also add the `code_mode_tool` column to a runs table created before
it.

## Assumptions

- PostgreSQL 11 or later: the stores use `ON CONFLICT`, `FOR UPDATE` in a CTE, `BYTEA`, advisory locks and, to list
  runs by prefix, `starts_with`.
- Retention: journals stay until deleted. `JdbcJournalStore.delete` deletes a finished run's row, and its records with
  it (`ON DELETE CASCADE`); the library's `DurableRuns` builds abandoning and retention on it.
- Isolation: the stores run their own transactions at READ COMMITTED, whatever the pool's default. Fencing rests on
  row locks on `<prefix>runs`: every write locks the run's row with its epoch condition, and PostgreSQL rechecks the
  condition after waiting for a concurrent claim.
- Durability: a call returns after its commit, so keep `synchronous_commit` on (the default) for these tables.
- `TEXT` cannot hold the NUL character (U+0000), so program outputs and tool failure messages, which may contain one,
  are stored as JSON string literals. Read them as text with `output::json #>> '{}'`. Arguments and successful
  results are JSON already and are stored as they are.

## Depend on it

Through a composite build, as for the library (see the [library's README](../README.md#depend-on-it)). With
`includeBuild("../koog-codemode/kotlin")` in your settings, add:

```kotlin
dependencies {
    implementation("dev.alessandrojcm:koog-codemode-jdbc:0.1.0")
    runtimeOnly("org.postgresql:postgresql:42.7.15")
}
```

## Tests

Both stores pass the library's contract suites (`JournalStoreContract`, `JournalStoreNodesContract` with a pool per
node, `SnapshotStoreContract`), and further tests cover lock ordering, timeouts and failed commits. The tests run a
real PostgreSQL from [zonky's embedded binaries](https://github.com/zonkyio/embedded-postgres), with no Docker and no network: macOS
(Apple silicon and Intel), Linux x64 and Windows x64.
