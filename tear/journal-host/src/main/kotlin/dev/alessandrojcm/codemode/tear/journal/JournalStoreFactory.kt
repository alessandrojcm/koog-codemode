package dev.alessandrojcm.codemode.tear.journal

import dev.alessandrojcm.codemode.durable.JournalStore
import java.util.ServiceLoader

/**
 * Makes the [JournalStore]s the model test runs against: one implementation per store, found by [name] through
 * [ServiceLoader]. To test another store, implement this with a public no-argument constructor, list the class in
 * `META-INF/services/dev.alessandrojcm.codemode.tear.journal.JournalStoreFactory` of a module on the host's runtime
 * classpath, and run `mise run tear:journal <name>` (see tear/README.md).
 *
 * One factory serves every trial of a run, so it can start its infrastructure (a database, a server) once and give each
 * trial an empty space of its own (a table prefix, a key prefix, a database number).
 */
interface JournalStoreFactory : AutoCloseable {
    /** The name `tear:journal` selects the factory by. */
    val name: String

    /**
     * Stores for one trial, over journals no other trial sees, all empty: one per name in [nodes], as separate
     * processes on separate nodes would each have one (with its own connections, where the store has any), and one
     * more to observe the journals with.
     *
     * A store that can should report each step of a node's call to [interleaving] (see [Interleaving]); the observer's
     * calls are never gated.
     */
    fun open(
        nodes: List<String>,
        interleaving: Interleaving = Interleaving.None,
    ): TrialStores

    /** Stops what the factory started. Runs once, when the host exits. */
    override fun close() {}
}

/** The stores of one trial. [close] drops the trial's journals, if the store keeps them anywhere that outlives it. */
class TrialStores(
    val nodes: Map<String, JournalStore>,
    val observer: JournalStore,
    private val onClose: () -> Unit = {},
) : AutoCloseable {
    override fun close() = onClose()
}

/** The factory named [name] among those on the classpath. */
fun journalStoreFactory(name: String): JournalStoreFactory {
    val factories = ServiceLoader.load(JournalStoreFactory::class.java).toList()
    return factories.firstOrNull { it.name == name }
        ?: error("No JournalStoreFactory named '$name'; found ${factories.map { it.name }}")
}
