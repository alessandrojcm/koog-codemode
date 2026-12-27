package dev.alessandrojcm.codemode.durable

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.completeWith
import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine

/** Runs [block] in a coroutine with no dispatcher, as `suspend fun main` does, and returns its result. */
internal suspend fun <T> withoutDispatcher(block: suspend () -> T): T {
    val result = CompletableDeferred<T>()
    block.startCoroutine(Continuation(EmptyCoroutineContext) { val _ = result.completeWith(it) })
    return result.await()
}
