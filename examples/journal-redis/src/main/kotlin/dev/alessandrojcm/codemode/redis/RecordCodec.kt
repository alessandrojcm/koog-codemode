package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.CallResult
import dev.alessandrojcm.codemode.durable.JournalRecord
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * A [JournalRecord] as an element of a run's records list: a JSON object, readable with `redis-cli LRANGE`.
 *
 * ```json
 * {"seq":0,"callId":2,"tool":"plus","args":"{\"a\":1,\"b\":2}","success":"3"}
 * {"seq":1,"callId":0,"tool":"divide","args":"{\"a\":1,\"b\":0}","failure":"Division by zero"}
 * ```
 *
 * The arguments and a successful result are JSON already, but are kept as strings so that they read back exactly as
 * written. The scripts never look inside a record: `seq` and the call id reach them as arguments of their own.
 */
internal object RecordCodec {
    private const val SEQ = "seq"
    private const val CALL_ID = "callId"
    private const val TOOL = "tool"
    private const val ARGS = "args"
    private const val SUCCESS = "success"
    private const val FAILURE = "failure"

    fun encode(record: JournalRecord): ByteArray =
        buildJsonObject {
            put(SEQ, record.seq)
            put(CALL_ID, record.callId)
            put(TOOL, record.tool)
            put(ARGS, record.argsJson)
            when (val result = record.result) {
                is CallResult.Success -> put(SUCCESS, result.json)
                is CallResult.Failure -> put(FAILURE, result.message)
            }
        }.toString().bytes()

    fun decode(bytes: ByteArray): JournalRecord {
        val json = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        return JournalRecord(
            callId = json.field(CALL_ID).long,
            seq = json.field(SEQ).long,
            tool = json.field(TOOL).content,
            argsJson = json.field(ARGS).content,
            result =
                json[SUCCESS]?.let { CallResult.Success(it.jsonPrimitive.content) }
                    ?: CallResult.Failure(json.field(FAILURE).content),
        )
    }

    private fun JsonObject.field(name: String) =
        checkNotNull(this[name]) { "Journal record without '$name': $this" }.jsonPrimitive
}
