package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.redis.Journals.header
import dev.alessandrojcm.codemode.redis.Journals.record
import eu.rekawek.toxiproxy.Proxy
import eu.rekawek.toxiproxy.ToxiproxyClient
import eu.rekawek.toxiproxy.model.ToxicDirection
import io.lettuce.core.ClientOptions
import io.lettuce.core.RedisCommandTimeoutException
import io.lettuce.core.RedisException
import io.lettuce.core.RedisURI
import io.lettuce.core.TimeoutOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.condition.EnabledIf
import org.testcontainers.containers.Network
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import org.testcontainers.toxiproxy.ToxiproxyContainer
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/**
 * Connections that fail in the middle of a write, before or after the script ran, against a real Redis. Replies are
 * delayed or lost with Toxiproxy between the store and Redis; writes are held before they run with `CLIENT PAUSE`.
 * Whatever happens to the caller, the journal holds each record whole and at most once.
 */
@EnabledIf(DockerCondition.LINUX_CONTAINERS)
@Testcontainers(disabledWithoutDocker = true)
class RedisConnectionFailureTest {
    /** A store whose connection goes through Toxiproxy, named [name], with [options]. */
    private fun proxiedStore(
        prefix: String,
        name: String,
        options: ClientOptions = ClientOptions.create(),
    ): RedisJournalStore {
        val listening = proxy.listen.substringAfterLast(':').toInt()
        val uri = RedisURI.create(toxiproxy.host, toxiproxy.getMappedPort(listening))
        return RedisJournalStore(redis.connect(name, options, uri), prefix)
    }

    @Test
    fun `a reply lost after the script ran leaves the record in the journal, once, for the recovery to replay`() =
        runTest(timeout = 60.seconds) {
            val prefix = redis.freshPrefix()
            val owner = RedisJournalStore(redis.shared, prefix)
            val epoch = owner.claim(header("run"), epoch = null).epoch
            owner.recordCall("run", epoch, record(0))
            // The owner's next append goes through Toxiproxy, on a connection that gives up on a reply after a
            // second, and its reply takes longer.
            val timeouts =
                ClientOptions.builder().timeoutOptions(TimeoutOptions.enabled(Duration.ofSeconds(1))).build()
            val store = proxiedStore(prefix, "late-replies", timeouts)

            val latency = proxy.toxics().latency("late-replies", ToxicDirection.DOWNSTREAM, REPLY_DELAY_MS)
            try {
                val _ = assertFailsWith<RedisCommandTimeoutException> { store.recordCall("run", epoch, record(1)) }
            } finally {
                latency.remove()
            }

            // The append ran although its caller saw a timeout: the record is there, whole and once, and the next
            // owner replays it rather than running the call again.
            assertEquals(listOf(record(0), record(1)), redis.admin.assertConsistent(prefix, "run"))
            val recovered = RedisJournalStore(redis.shared, prefix).claim(header("run"), epoch = null)
            assertEquals(Journal(header("run"), epoch + 1, listOf(record(0), record(1)), null), recovered)
        }

    @Test
    fun `a connection lost after the script ran is re-sent on reconnect and rejected as a duplicate`() =
        runTest(timeout = 60.seconds) {
            val prefix = redis.freshPrefix()
            val store = proxiedStore(prefix, "dropped-replies")
            val epoch = store.claim(header("run"), epoch = null).epoch
            val records = RedisKeys(prefix).records("run").decodeToString()

            val latency = proxy.toxics().latency("dropped-replies", ToxicDirection.DOWNSTREAM, REPLY_DELAY_MS)
            val failure =
                withContext(raceThreads) {
                    val append =
                        async {
                            try {
                                store.recordCall("run", epoch, record(0))
                                null
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: IllegalStateException) {
                                e
                            }
                        }
                    // The script has run; its reply is still on its way. Drop the connection under it.
                    awaitUntil { redis.admin.sync().llen(records) == 1L }
                    proxy.disable()
                    latency.remove()
                    proxy.enable()
                    append.await()
                }

            // Lettuce re-sent the append on its new connection (at least once), and the script refused the seq it
            // already holds. The caller sees a failure, and the journal holds the record once.
            assertEquals(true, failure?.message?.contains("already has a record with seq 0"), "a duplicate seq")
            assertEquals(listOf(record(0)), redis.admin.assertConsistent(prefix, "run"))
        }

    @Test
    fun `a connection killed before the script ran is re-sent once reconnected, and writes once`() =
        runTest(timeout = 60.seconds) {
            val prefix = redis.freshPrefix()
            val store = RedisJournalStore(redis.connect("paused-reconnecting"), prefix)
            val epoch = store.claim(header("run"), epoch = null).epoch

            val failure = killWhilePaused("paused-reconnecting") { store.recordCall("run", epoch, record(0)) }

            assertNull(failure, "the re-sent append succeeded")
            assertEquals(listOf(record(0)), redis.admin.assertConsistent(prefix, "run"))
        }

    @Test
    fun `without reconnecting, a connection killed before the script ran fails the call and writes nothing`() =
        runTest(timeout = 60.seconds) {
            val prefix = redis.freshPrefix()
            val noReconnect = ClientOptions.builder().autoReconnect(false).build()
            val store = RedisJournalStore(redis.connect("paused-once", noReconnect), prefix)
            val epoch = store.claim(header("run"), epoch = null).epoch

            val failure = killWhilePaused("paused-once") { store.recordCall("run", epoch, record(0)) }

            assertNotNull(failure, "the append failed with the connection")
            assertEquals(emptyList(), redis.admin.assertConsistent(prefix, "run"))
            RedisJournalStore(redis.shared, prefix).recordCall("run", epoch, record(0))
            assertEquals(listOf(record(0)), redis.admin.assertConsistent(prefix, "run"))
        }

    /**
     * Pauses Redis's writes, runs [write] until the server holds it unexecuted, kills the connection of the client
     * named [client], and unpauses. Returns the Redis failure [write] ended with, or `null` if it succeeded.
     */
    private suspend fun killWhilePaused(
        client: String,
        write: suspend () -> Unit,
    ): RedisException? =
        withContext(raceThreads) {
            val _ = redis.admin.execute("CLIENT", "PAUSE", "30000", "WRITE")
            try {
                val pending =
                    async {
                        try {
                            write()
                            null
                        } catch (e: RedisException) {
                            e
                        }
                    }
                val id = awaitUntilNotNull { postponedClientId(client) }
                val _ = redis.admin.execute("CLIENT", "KILL", "ID", id)
                delay(KILL_SETTLE_MS)
                val _ = redis.admin.execute("CLIENT", "UNPAUSE")
                pending.await()
            } finally {
                val _ = redis.admin.execute("CLIENT", "UNPAUSE")
            }
        }

    /** The id of the client named [name], if the server is holding a command of its until writes resume. */
    private fun postponedClientId(name: String): String? {
        val line =
            redis.admin
                .sync()
                .clientList()
                .lines()
                .firstOrNull { "name=$name " in it }
                ?: return null
        val fields = line.split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
        return fields.getValue("id").takeIf { 'b' in fields.getValue("flags") }
    }

    private suspend fun awaitUntil(condition: () -> Boolean) {
        awaitUntilNotNull { if (condition()) Unit else null }
    }

    private suspend fun <T : Any> awaitUntilNotNull(probe: () -> T?): T {
        repeat(POLLS) {
            probe()?.let { found -> return found }
            delay(POLL_INTERVAL_MS)
        }
        error("Gave up waiting; clients: ${redis.admin.sync().clientList()}")
    }

    companion object {
        private const val PROXIED_PORT = 8666
        private const val REPLY_DELAY_MS = 4_000L
        private const val KILL_SETTLE_MS = 200L
        private const val POLLS = 200
        private const val POLL_INTERVAL_MS = 25L

        private val network: Network = Network.newNetwork()

        @Container
        @JvmField
        val redis: RedisContainer = RedisContainer().on(network, "redis")

        @Container
        @JvmField
        val toxiproxy: ToxiproxyContainer =
            ToxiproxyContainer("ghcr.io/shopify/toxiproxy:2.12.0").withNetwork(network)

        /** Toxiproxy's proxy to Redis, through which [proxiedStore] connects. */
        private val proxy: Proxy by lazy {
            ToxiproxyClient(toxiproxy.host, toxiproxy.controlPort)
                .createProxy("redis", "0.0.0.0:$PROXIED_PORT", "redis:$REDIS_PORT")
        }
    }
}
