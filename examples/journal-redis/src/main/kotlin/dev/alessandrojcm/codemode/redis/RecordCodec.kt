package dev.alessandrojcm.codemode.redis

import dev.alessandrojcm.codemode.durable.RecordedCall
import dev.alessandrojcm.codemode.durable.RecordedResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/**
 * A [RecordedCall] as an element of a run's records list: a JSON object, readable with `redis-cli LRANGE`.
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

    fun encode(record: RecordedCall): ByteArray =
        buildJsonObject {
            put(SEQ, record.deliveryIndex)
            put(CALL_ID, record.callIndex)
            put(TOOL, record.tool)
            put(ARGS, record.argumentsJson)
            when (val result = record.result) {
                is RecordedResult.Returned -> put(SUCCESS, result.json)
                is RecordedResult.Threw -> put(FAILURE, result.message)
            }
        }.toString().bytes()

    fun decode(bytes: ByteArray): RecordedCall {
        val json = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        return RecordedCall(
            callIndex = json.field(CALL_ID).long,
            deliveryIndex = json.field(SEQ).long,
            tool = json.field(TOOL).content,
            argumentsJson = json.field(ARGS).content,
            result =
                json[SUCCESS]?.let { RecordedResult.Returned(it.jsonPrimitive.content) }
                    ?: RecordedResult.Threw(json.field(FAILURE).content),
        )
    }

    private fun JsonObject.field(name: String) =
        checkNotNull(this[name]) { "Journal record without '$name': $this" }.jsonPrimitive
}
