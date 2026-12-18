package dev.alessandrojcm.tone

import dev.alessandrojcm.examples.support.OpenCodeGo

/** Runs the agent in [ToneMode.CODE_MODE] instead of [ToneMode.TOOL_CALLING]. */
private const val CODE_MODE_FLAG = "--code-mode"

suspend fun main(args: Array<String>) {
    val apiKey = OpenCodeGo.apiKey()
    val mode = if (args.firstOrNull() == CODE_MODE_FLAG) ToneMode.CODE_MODE else ToneMode.TOOL_CALLING
    val document =
        args
            .drop(if (mode == ToneMode.CODE_MODE) 1 else 0)
            .joinToString(" ")
            .takeIf { it.isNotBlank() }
            ?: DEMO_DOCUMENT

    OpenCodeGo.executor(apiKey).use { executor ->
        val _ = analyseLogging(executor, document, mode, ::println)
    }
}
