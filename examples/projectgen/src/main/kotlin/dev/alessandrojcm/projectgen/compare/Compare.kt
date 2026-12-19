package dev.alessandrojcm.projectgen.compare

import dev.alessandrojcm.examples.support.Comparison
import dev.alessandrojcm.projectgen.DEFAULT_REQUEST
import dev.alessandrojcm.projectgen.GRADLE_BUILD
import dev.alessandrojcm.projectgen.Llm
import dev.alessandrojcm.projectgen.ProjectGenMode
import dev.alessandrojcm.projectgen.measuredRun

/**
 * Generates [DEFAULT_REQUEST]'s project `args[0]` times (default once) in each [ProjectGenMode], or only in the modes
 * named by the remaining arguments, one run at a time, each in a fresh temporary directory. A run is correct when
 * [GRADLE_BUILD] succeeds in its project afterwards, whatever the agent concluded.
 */
suspend fun main(args: Array<String>) {
    val task = "$DEFAULT_REQUEST\n\nCorrect: `${GRADLE_BUILD.joinToString(" ")}` exits 0 in the generated project."
    Comparison(ProjectGenMode.entries).run(args, task, ::println) { executor, llm, mode ->
        measuredRun(Llm(executor, llm.model, llm.params), DEFAULT_REQUEST, mode)
    }
}
