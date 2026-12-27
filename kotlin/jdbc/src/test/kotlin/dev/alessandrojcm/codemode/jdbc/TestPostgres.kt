package dev.alessandrojcm.codemode.jdbc

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher
import java.sql.Connection
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/**
 * One embedded PostgreSQL for the whole test JVM, started on first use and stopped when the JVM exits. Tests keep out
 * of each other's way with tables of their own: [freshPrefix].
 */
object TestPostgres {
    private val postgres: EmbeddedPostgres by lazy {
        EmbeddedPostgres
            .builder()
            // Slow CI machines, Windows above all, can take longer than the default 10 s to start a cluster.
            .setPGStartupWait(Duration.ofSeconds(60))
            .start()
            .also { started ->
                Runtime.getRuntime().addShutdownHook(
                    Thread {
                        shared.close()
                        started.close()
                    },
                )
            }
    }

    private val prefixes = AtomicInteger()

    /**
     * Threads for tests that block on the database (lock waits, paused commits) or race nodes against each other.
     * Daemon threads, so they never keep the JVM alive.
     */
    val threads: CoroutineDispatcher =
        Executors
            .newCachedThreadPool { task -> Thread(task, "jdbc-test").apply { isDaemon = true } }
            .asCoroutineDispatcher()

    /** A pool most tests share. */
    val shared: HikariDataSource by lazy { pool() }

    /** Two small pools standing in for two nodes, which the node race tests share; closed when the JVM exits. */
    val nodes: Pair<HikariDataSource, HikariDataSource> by lazy {
        (pool(size = NODE_POOL_SIZE) to pool(size = NODE_POOL_SIZE)).also { (a, b) ->
            Runtime.getRuntime().addShutdownHook(
                Thread {
                    a.close()
                    b.close()
                },
            )
        }
    }

    private const val NODE_POOL_SIZE = 4

    /** A new pool of its own, standing in for another node. Close it when done. */
    fun pool(
        size: Int = 8,
        statementTimeoutMs: Long? = null,
        isolation: String? = null,
    ): HikariDataSource {
        val config = HikariConfig()
        config.jdbcUrl = postgres.getJdbcUrl("postgres", "postgres")
        config.maximumPoolSize = size
        if (statementTimeoutMs != null) {
            config.addDataSourceProperty("options", "-c statement_timeout=$statementTimeoutMs")
        }
        config.transactionIsolation = isolation
        return HikariDataSource(config)
    }

    /** A table prefix no other test uses. */
    fun freshPrefix(): String = "t${prefixes.incrementAndGet()}_"

    /** A connection of [shared]'s that the test drives by hand. */
    fun <T> withConnection(block: (Connection) -> T): T = shared.connection.use(block)
}

/** Creates the tables for a fresh prefix in [dataSource] and returns the prefix. */
suspend fun freshTables(dataSource: DataSource = TestPostgres.shared): String {
    val prefix = TestPostgres.freshPrefix()
    JdbcSchema.create(dataSource, prefix)
    return prefix
}
