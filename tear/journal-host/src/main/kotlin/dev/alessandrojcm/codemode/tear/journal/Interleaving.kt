package dev.alessandrojcm.codemode.tear.journal

import dev.tear.host.schedule.StepScheduler
import dev.tear.host.schedule.Task
import java.util.concurrent.ExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Where a store's calls may be interleaved, for the `gated` mode: a [JournalStoreFactory] that supports it reports each
 * step a call takes inside the store (a SQL statement, a commit, a script) as a choice point, so tear decides the order
 * of a round's calls step by step instead of the JVM. A factory that ignores it is still tested, with each of its calls
 * taken as one step.
 */
interface Interleaving {
    /** Called on the calling thread before each step of a store call: it waits there until the scheduler picks it. */
    fun point(label: String)

    /**
     * Tells the scheduler how to see that the calling thread's store call is waiting on the store (a lock another call
     * holds) rather than working: it is then settled until that call moves on. Called once per connection or session.
     */
    fun waitsWhen(probe: () -> Boolean)

    /** No choice points: a store's calls run as the JVM schedules them. */
    object None : Interleaving {
        override fun point(label: String) {}

        override fun waitsWhen(probe: () -> Boolean) {}
    }
}

/**
 * Runs a round's tasks one step at a time, in the order a tear [StepScheduler] picks: every task waits at its next
 * choice point; once every task waits, has finished, or is blocked in the store, the scheduler picks one waiting task to
 * take its next step. The picks are tear's (`--schedule random|pct`, or the default order without), so a round
 * replays from its token.
 *
 * Replay rests on seeing lock waits: a task blocked in the store must be seen as blocked, and a task a commit released
 * as running again, before the next pick. [settle] looks twice, a few milliseconds apart; a host slower than that to
 * report a lock wait can make a pick, and so a replay, differ.
 */
class StatementGate(
    val scheduler: StepScheduler,
) : Interleaving {
    private enum class State { WAITING, RUNNING, DONE }

    private class Lane(
        val id: Int,
        val name: String,
    ) {
        var state = State.RUNNING
        var at = "start"
        var go = false
        var blocked: (() -> Boolean)? = null
    }

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val lanes = ThreadLocal<Lane?>()

    override fun point(label: String) {
        val lane = lanes.get() ?: return
        lock.withLock {
            lane.state = State.WAITING
            lane.at = label
            changed.signalAll()
            while (!lane.go) changed.await()
            lane.go = false
        }
    }

    override fun waitsWhen(probe: () -> Boolean) {
        val lane = lanes.get() ?: return
        lock.withLock { lane.blocked = probe }
    }

    /** Runs [tasks] (a name and a body each) on [threads] under the gate; their results, in order. */
    fun <T> run(
        tasks: List<Pair<String, () -> T>>,
        threads: ExecutorService,
    ): List<T> {
        val all = tasks.mapIndexed { id, (name, _) -> Lane(id, name) }
        val results =
            tasks.mapIndexed { id, (_, body) ->
                threads.submit<T> {
                    lanes.set(all[id])
                    try {
                        point("start")
                        body()
                    } finally {
                        lanes.remove()
                        lock.withLock {
                            all[id].state = State.DONE
                            changed.signalAll()
                        }
                    }
                }
            }
        while (true) {
            settle(all)
            val waiting = lock.withLock { all.filter { it.state == State.WAITING } }
            if (waiting.isEmpty()) {
                if (lock.withLock { all.all { it.state == State.DONE } }) break
                // Every live task is blocked in the store: a deadlock, which the store must break (PostgreSQL does).
                lock.withLock { changed.await(POLL_MS, TimeUnit.MILLISECONDS) }
                continue
            }
            // A task's label must stay the same (tear keeps one per task id and replays by it): its name, not its step.
            val picked = waiting[scheduler.pick(waiting.map { Task(it.id.toString(), it.name) })]
            lock.withLock {
                picked.state = State.RUNNING
                picked.go = true
                changed.signalAll()
            }
        }
        return results.map { it.get(SETTLE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
    }

    /**
     * Waits until no task is running: each waits at a point, has finished, or is blocked in the store, on two looks in a
     * row (a task a commit just released may still show as blocked for a moment).
     */
    private fun settle(all: List<Lane>) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SETTLE_TIMEOUT_MS)
        var quiet = 0
        while (true) {
            val running = lock.withLock { all.filter { it.state == State.RUNNING }.map { it to it.blocked } }
            quiet = if (running.all { (_, blocked) -> blocked?.invoke() == true }) quiet + 1 else 0
            if (quiet == 2 || (quiet == 1 && running.isEmpty())) return
            check(System.nanoTime() < deadline) {
                "tasks ${running.map { (lane, _) -> "${lane.name} after ${lane.at}" }} never reached their next step"
            }
            lock.withLock { changed.await(POLL_MS, TimeUnit.MILLISECONDS) }
        }
    }

    private companion object {
        const val POLL_MS = 2L
        const val SETTLE_TIMEOUT_MS = 20_000L
    }
}
