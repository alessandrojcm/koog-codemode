package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.redis.Journals.header
import dev.alessandrojcm.codemode.redis.Journals.record
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.condition.EnabledIf
import org.testcontainers.containers.Network
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The durability waits against a primary with a real replica, both with AOF fsynced on every write
 * (`appendfsync always`): once a write that waited returns, the replica has it.
 */
@EnabledIf(DockerCondition.LINUX_CONTAINERS)
@Testcontainers(disabledWithoutDocker = true)
class RedisReplicationTest {
    private suspend fun awaitReplicaLinked() =
        withContext(raceThreads) {
            repeat(POLLS) {
                if ("master_link_status:up" in replica.admin.sync().info("replication")) {
                    return@withContext
                }
                delay(POLL_INTERVAL_MS)
            }
            error("The replica never linked: ${replica.admin.sync().info("replication")}")
        }

    private suspend fun assertWaitedWritesReachTheReplica(durability: RedisDurability) {
        awaitReplicaLinked()
        val prefix = primary.freshPrefix()
        val store = RedisJournalStore(primary.connect("waiting"), prefix, durability)

        val epoch = store.claim(header("run"), epoch = null).epoch
        store.recordCall("run", epoch, record(0))
        store.recordCall("run", epoch, record(1))
        store.complete("run", epoch, "done")

        // Read on the replica as soon as the writes return: the read script declares no writes, so a replica runs it.
        val onReplica = RedisJournalStore(replica.shared, prefix).read("run")
        assertEquals(Journal(header("run"), epoch, listOf(record(0), record(1)), "done"), onReplica)
        assertEquals(listOf(record(0), record(1)), replica.admin.assertConsistent(prefix, "run"))
    }

    @Test
    fun `with Replicated, a write returns once the replica has received it`() =
        runTest(timeout = 60.seconds) {
            assertWaitedWritesReachTheReplica(RedisDurability.Replicated(1, 5.seconds))
        }

    @Test
    fun `with Fsynced and a replica, a write returns once both AOFs have it`() =
        runTest(timeout = 60.seconds) {
            assertWaitedWritesReachTheReplica(RedisDurability.Fsynced(replicas = 1, timeout = 5.seconds))
        }

    companion object {
        /** Up to 30 seconds for the replica to link: a slow CI runner takes several times longer than a laptop. */
        private const val POLLS = 1_200
        private const val POLL_INTERVAL_MS = 25L

        private val network: Network = Network.newNetwork()
        private val aof = arrayOf("--appendonly", "yes", "--appendfsync", "always")

        // By default a primary waits 5 seconds (repl-diskless-sync-delay) for more replicas before the first full sync,
        // which took up half of the time the replica had to link.
        @Container
        @JvmField
        val primary: RedisContainer =
            RedisContainer(*aof, "--repl-diskless-sync-delay", "0").on(network, "primary")

        @Container
        @JvmField
        val replica: RedisContainer =
            RedisContainer(*aof, "--replicaof", "primary", "$REDIS_PORT").on(network, "replica").dependsOn(primary)
    }
}
