package dev.alessandrojcm.codemode.durable

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import java.util.concurrent.ConcurrentHashMap

/**
 * Where a tool with side effects records each call's result by its call key, so that a call made again with the same
 * key gets the result of the first instead of applying the effect again. Use it through [once].
 *
 * Durable code mode runs the call that was in flight when a run died again on recovery, with the same call key
 * ([CodeModeTool.callKeyOf][dev.alessandrojcm.codemode.CodeModeTool.callKeyOf] explains when a key is stable). A tool
 * must then answer with the result it gave the first time, not just skip the effect: the program may branch on it,
 * and a different answer can make the recovered run take another path, or diverge from its journal.
 *
 * Applying an effect and recording it are two steps: a crash between them applies the effect again on recovery.
 * Closing that window needs the effect and the record in one transaction, such as a payment and its ledger row in one
 * database transaction, which only the tool's own storage can give; implement this interface on it.
 *
 * [InMemoryIdempotencyStore] keeps the results in this process. A deployment whose sessions may move between nodes
 * needs a store every node shares, as the journal is.
 *
 * Implementations must be safe to call from several coroutines at once.
 */
public interface IdempotencyStore {
    /** The result recorded as JSON for the call key [key], or `null` if none is. */
    public suspend fun get(key: String): String?

    /**
     * Records [resultJson] for the call key [key] unless a result is recorded for it already, and returns the result
     * recorded for it then: [resultJson], or the one recorded first.
     */
    public suspend fun putIfAbsent(
        key: String,
        resultJson: String,
    ): String
}

/**
 * An [IdempotencyStore] in this process's memory: it dedupes calls made again within the process, which is enough for
 * `LocalSupervisor` and an in-memory journal, and forgets them with the process. Give every agent instance that may
 * recover a session the same instance. It keeps every result for as long as it lives.
 */
public class InMemoryIdempotencyStore : IdempotencyStore {
    private val results = ConcurrentHashMap<String, String>()

    /** How many call keys have a recorded result. */
    public val size: Int get() = results.size

    override suspend fun get(key: String): String? = results[key]

    override suspend fun putIfAbsent(
        key: String,
        resultJson: String,
    ): String = results.putIfAbsent(key, resultJson) ?: resultJson
}

/**
 * Runs [effect] once per [callKey]: if the store has a result for it, returns that result, decoded with [serializer],
 * without running [effect]. Otherwise runs [effect], records its result as JSON, and returns the result recorded first,
 * which is [effect]'s unless a concurrent call with the same key recorded its own meanwhile.
 *
 * Record a failure the program should see the same way on recovery as a result, such as `{ok: false, message}`. An
 * exception [effect] throws records nothing, so a recovery runs the effect again: throw only when no effect took
 * place. Two calls with one key at once can both run [effect]; a durable program run makes each call key once, and a
 * supervisor runs one attempt of a session at a time.
 */
public suspend fun <T> IdempotencyStore.once(
    callKey: String,
    serializer: KSerializer<T>,
    effect: suspend () -> T,
): T {
    get(callKey)?.let { return Json.decodeFromString(serializer, it) }
    val result = effect()
    return Json.decodeFromString(serializer, putIfAbsent(callKey, Json.encodeToString(serializer, result)))
}

/** [once] with the serializer of [T]. */
public suspend inline fun <reified T> IdempotencyStore.once(
    callKey: String,
    noinline effect: suspend () -> T,
): T = once(callKey, serializer<T>(), effect)
