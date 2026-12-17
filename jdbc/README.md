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

## Tables

`JdbcSchema.ddl(prefix)` creates three tables, named with a prefix (`codemode_` by default, optionally
schema-qualified such as `app.codemode_`):

| Table | Key | Holds |
| --- | --- | --- |
| `<prefix>runs` | `run_id` | the journal header, the current epoch, the output once finished |
| `<prefix>records` | `(run_id, seq)`, unique `(run_id, call_id)` | the journal's records in delivery order |
| `<prefix>snapshots` | `(run_id, build)` | the snapshot with the most delivered results |

The same statements for the default prefix are in the classpath resource
`dev/alessandrojcm/codemode/jdbc/schema.sql`.

## Assumptions

- PostgreSQL only: the stores use `ON CONFLICT`, `FOR UPDATE` in a CTE, `BYTEA` and advisory locks.
- Isolation: the stores run their own transactions at READ COMMITTED, whatever the pool's default. Fencing rests on
  row locks on `<prefix>runs`: every write locks the run's row with its epoch condition, and PostgreSQL rechecks the
  condition after waiting for a concurrent acquire.
- Durability: a call returns after its commit, so keep `synchronous_commit` on (the default) for these tables.
- `TEXT` cannot hold the NUL character (U+0000). A tool failure message or a program output containing one fails the
  write with the driver's `SQLException`.

## Depend on it

Through a composite build, as for the library (see the main README). With `includeBuild("../koog-codemode")` in your
settings, add:

```kotlin
dependencies {
    implementation("dev.alessandrojcm:koog-codemode-jdbc:0.1.0")
    runtimeOnly("org.postgresql:postgresql:42.7.15")
}
```

## Tests

Both stores pass the library's contract suites (`JournalStoreContract`, `SnapshotStoreContract`), and further tests
cover nodes racing with separate pools, lock ordering, timeouts and failed commits. The tests run a real PostgreSQL
from [zonky's embedded binaries](https://github.com/zonkyio/embedded-postgres), with no Docker and no network: macOS
(Apple silicon and Intel), Linux x64 and Windows x64.
