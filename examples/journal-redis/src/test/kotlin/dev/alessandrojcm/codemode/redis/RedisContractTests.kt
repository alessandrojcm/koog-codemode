package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.JournalStoreContract
import dev.alessandrojcm.codemode.durable.JournalStoreNodesContract
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.durable.SnapshotStoreContract
import org.junit.jupiter.api.condition.EnabledIf
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.test.assertEquals

/** The library's [JournalStoreContract], against a real Redis. Each test gets a key prefix of its own. */
@EnabledIf(DockerCondition.LINUX_CONTAINERS)
@Testcontainers(disabledWithoutDocker = true)
class RedisJournalStoreContractTest : JournalStoreContract(raceThreads) {
    override suspend fun newStore(): JournalStore = RedisJournalStore(redis.shared, redis.freshPrefix())

    /** Lettuce completes replies on its event loop's threads, which a caller with no dispatcher must not resume on. */
    override fun isStoreThread(thread: Thread): Boolean = thread.name.startsWith("lettuce-")

    companion object {
        @Container
        @JvmField
        val redis = RedisContainer()
    }
}

/**
 * The library's [JournalStoreNodesContract], against a real Redis: two nodes' stores on one prefix, each with a client
 * and connection of its own. After each race, the run's keys must agree with each other.
 */
@EnabledIf(DockerCondition.LINUX_CONTAINERS)
@Testcontainers(disabledWithoutDocker = true)
class RedisJournalStoreNodesTest : JournalStoreNodesContract(raceThreads) {
    private var prefix = ""

    override suspend fun newNodes(): Pair<JournalStore, JournalStore> {
        prefix = redis.freshPrefix()
        return RedisJournalStore(redis.connect("node-a"), prefix) to RedisJournalStore(redis.connect("node-b"), prefix)
    }

    override suspend fun assertConsistent(
        runId: String,
        journal: Journal?,
    ) {
        assertEquals(journal?.records.orEmpty(), redis.admin.assertConsistent(prefix, runId))
    }

    companion object {
        @Container
        @JvmField
        val redis = RedisContainer("--appendonly", "yes", "--appendfsync", "everysec")
    }
}

/** The library's [SnapshotStoreContract], against a real Redis. Each test gets a key prefix of its own. */
@EnabledIf(DockerCondition.LINUX_CONTAINERS)
@Testcontainers(disabledWithoutDocker = true)
class RedisSnapshotStoreContractTest : SnapshotStoreContract(raceThreads) {
    override suspend fun newStore(): SnapshotStore = RedisSnapshotStore(redis.shared, redis.freshPrefix())

    override fun isStoreThread(thread: Thread): Boolean = thread.name.startsWith("lettuce-")

    companion object {
        @Container
        @JvmField
        val redis = RedisContainer()
    }
}
