package dev.alessandrojcm.codemode.supervision

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * Checks [LocalSupervisor] against the [Supervisor] contract. Its sessions run in a scope with no dispatcher, so on
 * `Dispatchers.Default`, which the test cancels afterwards.
 */
class LocalSupervisorContractTest : SupervisorContract() {
    private val scope = CoroutineScope(SupervisorJob())

    override suspend fun supervisor(
        agents: List<SupervisedAgent<*, *>>,
        maxAttempts: Int,
    ): Supervisor = LocalSupervisor(maxAttempts.toLong(), scope = scope)

    override fun closeSupervisor() {
        scope.cancel()
    }
}
