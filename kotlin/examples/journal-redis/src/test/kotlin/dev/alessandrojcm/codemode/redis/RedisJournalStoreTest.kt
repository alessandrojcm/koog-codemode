package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.FencedOutException
import dev.alessandrojcm.codemode.durable.Journal
import dev.alessandrojcm.codemode.durable.RecordedResult
import dev.alessandrojcm.codemode.redis.Journals.header
import dev.alessandrojcm.codemode.redis.Journals.record
import io.lettuce.core.RedisCommandExecutionException
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.condition.EnabledIf
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * What the JournalStore contracts can't check: scripts that fail, exact epochs, key encoding, and the durability
 * waits. The node races are in [RedisJournalStoreNodesTest]. Redis runs with AOF on, for [RedisDurability.Fsynced].
 */
@EnabledIf(DockerCondition.LINUX_CONTAINERS)
@Testcontainers(disabledWithoutDocker = true)
class RedisJournalStoreTest {
    @Test
    fun `epochs beyond what a Lua number holds exactly stay exact`() =
        runTest {
            val store = RedisJournalStore(redis.shared, redis.freshPrefix())
            // 2^53 + 1 is the first integer a double can't hold: as a Lua number it would read as 2^53.
            val big = (1L shl 53) + 1

            assertEquals(big, store.claim(header("run"), epoch = big).epoch)
            val _ = assertFailsWith<FencedOutException> { store.claim(header("run"), epoch = big) }
            assertEquals(big + 1, store.claim(header("run"), epoch = null).epoch)
            val _ = assertFailsWith<FencedOutException> { store.recordCall("run", big, record(0)) }
            store.recordCall("run", big + 1, record(0))
            assertEquals(Long.MAX_VALUE, store.claim(header("run"), epoch = Long.MAX_VALUE).epoch)

            // There is no epoch after Long.MAX_VALUE: Redis refuses to overflow, and nothing changes.
            val _ = assertFailsWith<RedisCommandExecutionException> { store.claim(header("run"), epoch = null) }
            assertEquals(Journal(header("run"), Long.MAX_VALUE, listOf(record(0)), null), store.read("run"))
        }

    @Test
    fun `run ids with braces and percent signs get keys of their own`() =
        runTest {
            val prefix = redis.freshPrefix()
            val store = RedisJournalStore(redis.shared, prefix)
            val runIds = listOf("a}b", "a%7Db", "{a}", "%7Ba%7D", "", "}")

            runIds.forEachIndexed { i, runId ->
                val epoch = store.claim(header(runId), epoch = (i + 1).toLong()).epoch
                store.recordCall(runId, epoch, record(0, node = "run $i"))
            }

            runIds.forEachIndexed { i, runId ->
                val journal = checkNotNull(store.read(runId))
                assertEquals((i + 1).toLong(), journal.epoch)
                assertEquals(listOf(record(0, node = "run $i")), journal.calls)
            }
            assertEquals(
                runIds.size * 3,
                redis.admin
                    .sync()
                    .keys("$prefix*")
                    .size,
            )
        }

    @Test
    fun `stores with different prefixes keep separate journals, and a prefix may not hold braces`() =
        runTest {
            val one = RedisJournalStore(redis.shared, redis.freshPrefix())
            val two = RedisJournalStore(redis.shared, redis.freshPrefix())

            val _ = one.claim(header("run"), epoch = null)

            assertNull(two.read("run"))
            val _ = assertFailsWith<IllegalArgumentException> { RedisJournalStore(redis.shared, "app{1}:") }
            val _ = assertFailsWith<IllegalArgumentException> { RedisSnapshotStore(redis.shared, "app}") }
        }

    @Test
    fun `a server out of memory refuses the scripts before they write, and reads still work`() =
        runTest {
            val prefix = redis.freshPrefix()
            val store = RedisJournalStore(redis.shared, prefix)
            val epoch = store.claim(header("run"), epoch = null).epoch
            store.recordCall("run", epoch, record(0))

            redis.admin.sync().configSet("maxmemory", "1")
            try {
                listOf(
                    assertFailsWith<RedisCommandExecutionException> { store.recordCall("run", epoch, record(1)) },
                    assertFailsWith<RedisCommandExecutionException> { store.complete("run", epoch, "done") },
                    assertFailsWith<RedisCommandExecutionException> { store.claim(header("run"), epoch = null) },
                ).forEach { assertTrue(it.message.orEmpty().startsWith("OOM"), it.message) }
                assertEquals(Journal(header("run"), epoch, listOf(record(0)), null), store.read("run"))
            } finally {
                redis.admin.sync().configSet("maxmemory", "0")
            }

            store.recordCall("run", epoch, record(1))
            assertEquals(listOf(record(0), record(1)), redis.admin.assertConsistent(prefix, "run"))
        }

    @Test
    fun `a key of the wrong type fails a script before it writes`() =
        runTest {
            val prefix = redis.freshPrefix()
            val store = RedisJournalStore(redis.shared, prefix)
            val epoch = store.claim(header("run"), epoch = null).epoch
            store.recordCall("run", epoch, record(0))
            val records = RedisKeys(prefix).records("run").decodeToString()
            val index = RedisKeys(prefix).index("run").decodeToString()
            // Something else overwrote the records list: the append must not write the index and then fail.
            val saved = redis.admin.sync().lrange(records, 0, -1)
            val _ = redis.admin.sync().del(records)
            val _ = redis.admin.sync().set(records, "not a list")

            val failure = assertFailsWith<RedisCommandExecutionException> { store.recordCall("run", epoch, record(1)) }

            assertTrue(failure.message.orEmpty().startsWith("CODEMODE_CORRUPT"), failure.message)
            assertEquals(mapOf("seq:0" to "0", "call:0" to "0"), redis.admin.sync().hgetall(index))
            val _ = redis.admin.sync().del(records)
            val _ = redis.admin.sync().rpush(records, *saved.toTypedArray())
            store.recordCall("run", epoch, record(1))
            assertEquals(listOf(record(0), record(1)), redis.admin.assertConsistent(prefix, "run"))
        }

    @Test
    fun `scripts flushed from the server's cache are sent again`() =
        runTest {
            val store = RedisJournalStore(redis.shared, redis.freshPrefix())
            val epoch = store.claim(header("run"), epoch = null).epoch

            val _ = redis.admin.sync().scriptFlush()
            store.recordCall("run", epoch, record(0))
            val _ = redis.admin.sync().scriptFlush()
            store.complete("run", epoch, "done")
            val _ = redis.admin.sync().scriptFlush()

            assertEquals(Journal(header("run"), epoch, listOf(record(0)), "done"), store.read("run"))
            assertEquals(
                listOf(true),
                redis.admin
                    .sync()
                    .scriptExists(RedisScript.READ.sha),
            )
        }

    @Test
    fun `outputs, failure messages and arguments round-trip byte for byte`() =
        runTest {
            val store = RedisJournalStore(redis.shared, redis.freshPrefix())
            val epoch = store.claim(header("run"), epoch = null).epoch
            val failure =
                record(0).copy(
                    argumentsJson = """{ "text" : "tab\t, \"quote\", é" }""",
                    result = RecordedResult.Threw("bad \u0000 input, ü, 🚀"),
                )
            val success = record(1).copy(result = RecordedResult.Returned("1.50"))
            store.recordCall("run", epoch, failure)
            store.recordCall("run", epoch, success)
            store.complete("run", epoch, "out\u0000put\n")

            assertEquals(Journal(header("run"), epoch, listOf(failure, success), "out\u0000put\n"), store.read("run"))
        }

    @Test
    fun `with Fsynced, writes return once the AOF has them`() =
        runTest(timeout = 30.seconds) {
            val prefix = redis.freshPrefix()
            val store =
                RedisJournalStore(redis.connect("fsynced"), prefix, RedisDurability.Fsynced(timeout = 5.seconds))

            val epoch = store.claim(header("run"), epoch = null).epoch
            store.recordCall("run", epoch, record(0))
            store.complete("run", epoch, "done")

            assertEquals(Journal(header("run"), epoch, listOf(record(0)), "done"), store.read("run"))
        }

    @Test
    fun `with Replicated and no replica, a write fails its wait but stays applied`() =
        runTest(timeout = 30.seconds) {
            val prefix = redis.freshPrefix()
            val durability = RedisDurability.Replicated(1, 200.milliseconds)
            val waiting = RedisJournalStore(redis.connect("replicated"), prefix, durability)
            val plain = RedisJournalStore(redis.shared, prefix)
            val epoch = plain.claim(header("run"), epoch = null).epoch

            val failure = assertFailsWith<RedisDurabilityException> { waiting.recordCall("run", epoch, record(0)) }

            assertEquals(durability, failure.durability)
            // The write stands: a recovery replays it, as for any write whose reply was lost.
            assertEquals(listOf(record(0)), redis.admin.assertConsistent(prefix, "run"))
        }

    companion object {
        @Container
        @JvmField
        val redis = RedisContainer("--appendonly", "yes", "--appendfsync", "everysec")
    }
}
