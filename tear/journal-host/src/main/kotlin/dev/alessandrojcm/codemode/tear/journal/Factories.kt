package dev.alessandrojcm.codemode.tear.journal

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.alessandrojcm.codemode.durable.InMemoryJournalStore
import dev.alessandrojcm.codemode.jdbc.JdbcJournalStore
import dev.alessandrojcm.codemode.jdbc.JdbcSchema
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** [InMemoryJournalStore]: one store per trial, which every node shares, as the threads of one process would. */
class InMemoryFactory : JournalStoreFactory {
    override val name: String = "in-memory"

    // Its calls take one lock each: one step, with nothing to interleave.
    override fun open(
        nodes: List<String>,
        interleaving: Interleaving,
    ): TrialStores {
        val store = InMemoryJournalStore()
        return TrialStores(nodes.associateWith { store }, store)
    }
}

/**
 * [JdbcJournalStore] on an embedded PostgreSQL started once per host process. Each node has a connection pool of its
 * own, as separate JVMs would, and each trial its own tables (a fresh table prefix), dropped when it closes.
 */
class JdbcFactory : JournalStoreFactory {
    override val name: String = "jdbc"

    private val postgres: EmbeddedPostgres by lazy {
        EmbeddedPostgres
            .builder()
            .setPGStartupWait(Duration.ofSeconds(60))
            .start()
    }
    private val pools = ConcurrentHashMap<String, HikariDataSource>()
    private val trials = AtomicInteger()

    private fun pool(name: String): HikariDataSource =
        pools.computeIfAbsent(name) {
            val config = HikariConfig()
            config.jdbcUrl = postgres.getJdbcUrl("postgres", "postgres")
            config.maximumPoolSize = POOL_SIZE
            config.poolName = "journal-$name"
            HikariDataSource(config)
        }

    override fun open(
        nodes: List<String>,
        interleaving: Interleaving,
    ): TrialStores {
        val prefix = "t${trials.incrementAndGet()}_"
        val admin = pool(OBSERVER)
        runBlocking { JdbcSchema.create(admin, prefix) }
        val store = { node: String ->
            if (interleaving === Interleaving.None) {
                JdbcJournalStore(pool(node), prefix)
            } else {
                // On the calling thread, which the gate knows, instead of an IO thread it doesn't.
                JdbcJournalStore(gated(pool(node), interleaving, ::waitsForLock), prefix, Dispatchers.Unconfined)
            }
        }
        return TrialStores(
            nodes = nodes.associateWith(store),
            observer = JdbcJournalStore(admin, prefix),
            onClose = {
                admin.connection.use { connection ->
                    connection.createStatement().use { statement ->
                        // Records reference runs; drop them first.
                        listOf("records", "runs", "snapshots").forEach {
                            val _ = statement.execute("DROP TABLE IF EXISTS $prefix$it")
                        }
                    }
                }
            },
        )
    }

    /** Whether the backend [pid]'s statement waits for a lock (a row lock another transaction holds). */
    private fun waitsForLock(pid: Int): Boolean =
        pool(OBSERVER).connection.use { connection ->
            connection.prepareStatement("SELECT wait_event_type FROM pg_stat_activity WHERE pid = ?").use { statement ->
                statement.setInt(1, pid)
                statement.executeQuery().use { rows -> rows.next() && rows.getString(1) == "Lock" }
            }
        }

    override fun close() {
        pools.values.forEach(HikariDataSource::close)
        postgres.close()
    }

    private companion object {
        const val OBSERVER = "observer"

        /** Enough for a node's calls in one round (at most the test's concurrency) to run at once. */
        const val POOL_SIZE = 3
    }
}
