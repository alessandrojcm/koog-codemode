package dev.alessandrojcm.codemode.tear.journal

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.PreparedStatement
import javax.sql.DataSource

/**
 * [dataSource] whose connections stop at [interleaving]'s points before each statement runs and before each commit, so
 * the gate decides the order of concurrent transactions statement by statement. [lockWait] tells, by a connection's
 * PostgreSQL backend pid, whether its statement is waiting on a lock another transaction holds.
 */
fun gated(
    dataSource: DataSource,
    interleaving: Interleaving,
    lockWait: (pid: Int) -> Boolean,
): DataSource =
    proxy(dataSource) { method, _, call ->
        val result = call()
        if (method.name == "getConnection") gated(result as Connection, interleaving, lockWait) else result
    }

private fun gated(
    connection: Connection,
    interleaving: Interleaving,
    lockWait: (pid: Int) -> Boolean,
): Connection {
    val pid =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT pg_backend_pid()").use { rows ->
                check(rows.next())
                rows.getInt(1)
            }
        }
    interleaving.waitsWhen { lockWait(pid) }
    return proxy(connection) { method, args, call ->
        when (method.name) {
            "commit" -> {
                interleaving.point("commit")
                call()
            }

            "prepareStatement" -> {
                val label = describe(args[0] as String)
                proxy(call() as PreparedStatement) { statementMethod, _, execute ->
                    if (statementMethod.name.startsWith("execute")) interleaving.point(label)
                    execute()
                }
            }

            else -> {
                call()
            }
        }
    }
}

/** A statement's first words, as a choice point's label: `INSERT INTO t1_runs`, `WITH owner AS (`. */
private fun describe(sql: String): String = sql.trim().replace(Regex("\\s+"), " ").take(LABEL_LENGTH)

private const val LABEL_LENGTH = 32

/** [target] behind a proxy that hands each call to [handle], with the call to [target] itself to make or skip. */
private inline fun <reified T : Any> proxy(
    target: T,
    crossinline handle: (Method, Array<Any?>, () -> Any?) -> Any?,
): T =
    Proxy.newProxyInstance(Interleaving::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
        val arguments = args ?: emptyArray()
        handle(method, arguments) {
            try {
                method.invoke(target, *arguments)
            } catch (e: InvocationTargetException) {
                // The store looks at what the driver threw (an SQLException's state), not at the reflection wrapper.
                throw e.targetException
            }
        }
    } as T
