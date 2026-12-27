package dev.alessandrojcm.codemode.redis

import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.api.async.RedisAsyncCommands
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import java.security.MessageDigest

/**
 * A Lua script from this package's resources, run by its SHA1 digest (`EVALSHA`), and sent in full (`EVAL`) only when
 * the server doesn't have it cached: after a restart, a failover or `SCRIPT FLUSH`. `EVAL` caches it again.
 *
 * Both forms run the same script, which Redis runs atomically, so falling back never runs a script twice: `EVALSHA`
 * fails with `NOSCRIPT` before running anything.
 */
internal class RedisScript(
    name: String,
) {
    private val source: ByteArray =
        checkNotNull(RedisScript::class.java.getResourceAsStream("$name.lua")) { "Missing script $name.lua" }
            .use { it.readBytes() }

    /** The digest Redis caches the script under: the SHA1 of its source, in lower-case hex. */
    val sha: String = MessageDigest.getInstance("SHA-1").digest(source).toHexString()

    /** Runs the script on [commands] with [keys] and [args], and returns its reply as Lettuce decodes [type]. */
    suspend fun <T> run(
        commands: RedisAsyncCommands<ByteArray, ByteArray>,
        type: ScriptOutputType,
        keys: Array<ByteArray>,
        vararg args: ByteArray,
    ): T =
        try {
            commands.evalsha<T>(sha, type, keys, *args).await()
        } catch (_: RedisNoScriptException) {
            commands.eval<T>(source, type, keys, *args).await()
        }

    companion object {
        val CLAIM = RedisScript("claim")
        val READ = RedisScript("read")
        val RECORD_CALL = RedisScript("record-call")
        val COMPLETE = RedisScript("complete")
        val DELETE = RedisScript("delete")
        val SNAPSHOT_PUT = RedisScript("snapshot-put")
    }
}

/**
 * Runs [block], which awaits Lettuce futures, on [dispatcher], so its caller resumes there afterwards.
 *
 * A Lettuce future completes on Lettuce's event-loop thread, and `await` resumes a coroutine with no dispatcher of its
 * own (a `suspend fun main`, `Dispatchers.Unconfined`) right there. Whatever that caller does next would then hold up
 * every reply on the connection; a blocking call such as `RedisClient.shutdown()` would deadlock it.
 */
internal suspend fun <T> offEventLoop(
    dispatcher: CoroutineDispatcher,
    block: suspend () -> T,
): T = withContext(dispatcher) { block() }

/** What a reply element is, for error messages: its type, or `nil`. */
internal fun describe(element: Any?): String = element?.let { it::class.simpleName } ?: "nil"

/** This text in UTF-8, as Redis keys and arguments are passed. */
internal fun String.bytes(): ByteArray = encodeToByteArray()

/** The element at [index] of a script's array reply, as text: a bulk string, which Lettuce hands over as bytes. */
internal fun List<Any?>.text(index: Int): String {
    val element = getOrNull(index)
    return checkNotNull(element as? ByteArray) {
        "Expected text at $index of the script's reply, got ${describe(element)}"
    }.decodeToString()
}
