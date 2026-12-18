package dev.alessandrojcm.codemode.durable

import ai.koog.agents.core.agent.GraphAIAgent
import ai.koog.agents.snapshot.feature.Persistence
import ai.koog.agents.snapshot.providers.PersistenceStorageProvider

/**
 * What durable code mode keeps for a session across agent instances: Koog's graph [checkpoints] for `Persistence`, and
 * code mode's program-run [journal] and [snapshots] for [DurableCodeMode]. Give every agent instance that may recover
 * the same sessions the same storage: one per process with a
 * [LocalSupervisor][dev.alessandrojcm.codemode.supervision.LocalSupervisor], or stores shared across nodes.
 *
 * @property journal where program runs keep their journals.
 * @property checkpoints where Koog's `Persistence` keeps the graph's checkpoints.
 * @property snapshots where program runs keep their snapshots; `null` takes none.
 * @property snapshotEvery how many results a program run delivers before it asks for the next snapshot.
 */
public class DurableStorage(
    public val journal: JournalStore,
    public val checkpoints: PersistenceStorageProvider<*>,
    public val snapshots: SnapshotStore? = null,
    public val snapshotEvery: Int = DurableProgramRun.DEFAULT_SNAPSHOT_EVERY,
)

/**
 * Installs Koog's `Persistence` on [storage]'s checkpoints, checkpointing after every node, then [DurableCodeMode] on
 * its journal and snapshots, configured further by [configure] (to listen to program runs, say).
 *
 * Install it after the features that should see a failed code-mode call, such as event handlers and OpenTelemetry: a
 * code-mode call that must stop the agent run is reported as failed only to the features installed before
 * [DurableCodeMode].
 */
public fun GraphAIAgent.FeatureContext.installDurableCodeMode(
    storage: DurableStorage,
    configure: DurableCodeMode.Config.() -> Unit = {},
) {
    install(Persistence) {
        this.storage = storage.checkpoints
        enableAutomaticPersistence = true
    }
    install(DurableCodeMode) {
        journal = storage.journal
        snapshots = storage.snapshots
        snapshotEvery = storage.snapshotEvery
        configure()
    }
}
