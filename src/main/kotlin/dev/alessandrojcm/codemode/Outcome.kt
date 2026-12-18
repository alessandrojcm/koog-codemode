package dev.alessandrojcm.codemode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.supervisorScope
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Runs [block] as a child coroutine with [context] added and returns how it ended: its value, or the exception it
 * failed with, which may be a [CancellationException][kotlin.coroutines.cancellation.CancellationException] if it
 * cancelled itself. Cancelling the caller cancels [block] and throws, as usual.
 *
 * For code that must look at every failure, such as a supervisor or a run that reports its failure before rethrowing
 * it, without catching exceptions around suspend calls.
 */
internal suspend fun <T> outcomeOf(
    context: CoroutineContext = EmptyCoroutineContext,
    block: suspend CoroutineScope.() -> T,
): Result<T> =
    supervisorScope {
        val running = async(context, block = block)
        val ended = CompletableDeferred<Throwable?>()
        val _ = running.invokeOnCompletion { cause -> val _ = ended.complete(cause) }
        val cause = ended.await()
        if (cause == null) Result.success(running.await()) else Result.failure(cause)
    }
