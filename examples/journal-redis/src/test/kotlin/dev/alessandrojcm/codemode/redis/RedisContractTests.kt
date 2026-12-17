package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.JournalStore
import dev.alessandrojcm.codemode.durable.JournalStoreContract
import dev.alessandrojcm.codemode.durable.SnapshotStore
import dev.alessandrojcm.codemode.durable.SnapshotStoreContract
import org.junit.jupiter.api.condition.EnabledIf
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

/** The library's [JournalStoreContract], against a real Redis. Each test gets a key prefix of its own. */
@EnabledIf(DockerCondition.LINUX_CONTAINERS)
@Testcontainers(disabledWithoutDocker = true)
class RedisJournalStoreContractTest : JournalStoreContract(raceThreads) {
    override suspend fun newStore(): JournalStore = RedisJournalStore(redis.shared, redis.freshPrefix())

    companion object {
        @Container
        @JvmField
        val redis = RedisContainer()
    }
}

/** The library's [SnapshotStoreContract], against a real Redis. Each test gets a key prefix of its own. */
@EnabledIf(DockerCondition.LINUX_CONTAINERS)
@Testcontainers(disabledWithoutDocker = true)
class RedisSnapshotStoreContractTest : SnapshotStoreContract(raceThreads) {
    override suspend fun newStore(): SnapshotStore = RedisSnapshotStore(redis.shared, redis.freshPrefix())

    companion object {
        @Container
        @JvmField
        val redis = RedisContainer()
    }
}
