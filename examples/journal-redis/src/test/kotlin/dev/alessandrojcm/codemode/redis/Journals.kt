package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.JournalHeader
import dev.alessandrojcm.codemode.durable.RecordedCall
import dev.alessandrojcm.codemode.durable.RecordedResult
import io.lettuce.core.api.StatefulRedisConnection
import kotlin.test.assertEquals
import kotlin.time.Instant

/** What the tests journal. */
object Journals {
    fun header(runId: String): JournalHeader =
        JournalHeader(runId, "hash", 42, Instant.fromEpochMilliseconds(1_700_000_000_000))

    fun record(
        seq: Long,
        node: String = "node",
    ): RecordedCall = RecordedCall(seq, seq, node, """{"seq":$seq}""", RecordedResult.Returned("$seq"))
}

/**
 * Asserts that [runId]'s keys under [prefix], as stored, agree with each other: the records' seqs are `0` to `n - 1`
 * in order, and the index holds exactly their seqs and call ids. A write that half-happened would break this.
 * Returns the records.
 */
fun StatefulRedisConnection<String, String>.assertConsistent(
    prefix: String,
    runId: String,
): List<RecordedCall> {
    val keys = RedisKeys(prefix)
    val records =
        sync()
            .lrange(keys.records(runId).decodeToString(), 0, -1)
            .map { RecordCodec.decode(it.encodeToByteArray()) }
    val index = sync().hgetall(keys.index(runId).decodeToString())
    assertEquals(records.indices.map { it.toLong() }, records.map { it.deliveryIndex }, "records in seq order, no gaps")
    val expectedIndex =
        records
            .flatMap {
                listOf("seq:${it.deliveryIndex}" to "${it.callIndex}", "call:${it.callIndex}" to "${it.deliveryIndex}")
            }.toMap()
    assertEquals(expectedIndex, index, "the index matches the records")
    return records
}
