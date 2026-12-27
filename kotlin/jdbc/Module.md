# Module koog-codemode-jdbc

PostgreSQL storage for durable code mode. Durable code mode saves each tool result a program receives in a journal,
so that a program can pick up where it stopped after a crash. The in-memory stores in the main library only help
within one process. These stores keep journals and snapshots in PostgreSQL, so a program that started on one machine
can finish on another.

```kotlin
val dataSource: DataSource = HikariDataSource(config) // any pooled DataSource, with the PostgreSQL driver
JdbcSchema.create(dataSource)                         // creates the tables if they don't exist

// Koog's checkpoints, in the same database (module ai.koog:agents-features-sql)
val checkpoints = PostgresPersistenceStorageProvider(Database.connect(dataSource))
checkpoints.migrate()

val storage = DurableStorage(JdbcJournalStore(dataSource), checkpoints, JdbcSnapshotStore(dataSource))
// then, in each agent's installFeatures:
installDurableCodeMode(storage)
```

The [guide](https://github.com/alessandrojcm/koog-codemode/blob/main/kotlin/docs/guide.md#surviving-a-crash-durable-code-mode)
explains journals, checkpoints and snapshots.
[examples/journal-postgres](https://github.com/alessandrojcm/koog-codemode/tree/main/kotlin/examples/journal-postgres) runs
an agent in one process that crashes, and recovers it in a second process. The
[module's README](https://github.com/alessandrojcm/koog-codemode/blob/main/kotlin/jdbc/README.md) lists the tables.

# Package dev.alessandrojcm.codemode.jdbc

[JdbcJournalStore][dev.alessandrojcm.codemode.jdbc.JdbcJournalStore] and
[JdbcSnapshotStore][dev.alessandrojcm.codemode.jdbc.JdbcSnapshotStore] are the stores.
[JdbcSchema][dev.alessandrojcm.codemode.jdbc.JdbcSchema] creates their tables.
