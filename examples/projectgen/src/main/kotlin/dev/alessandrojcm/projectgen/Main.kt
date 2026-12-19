package dev.alessandrojcm.projectgen

import dev.alessandrojcm.examples.support.OpenCodeGo
import java.nio.file.Files

/** Uses DeepSeek V4.1 Flash instead of Hy4 Flash, for when Koog can't handle Hy4 Flash's responses. */
private const val DEEPSEEK_FLAG = "--deepseek"

/** Runs the agent in [ProjectGenMode.TOOL_CALLING] instead of [ProjectGenMode.CODE_MODE]. */
private const val TOOL_CALLING_FLAG = "--tool-calling"

private val FLAGS = setOf(DEEPSEEK_FLAG, TOOL_CALLING_FLAG)

/** `[--deepseek] [--tool-calling] [request...]`, flags in either order, before the request. */
suspend fun main(args: Array<String>) {
    val apiKey = OpenCodeGo.apiKey()
    val flags = args.takeWhile { it in FLAGS }
    val mode = if (TOOL_CALLING_FLAG in flags) ProjectGenMode.TOOL_CALLING else ProjectGenMode.CODE_MODE
    val request = args.drop(flags.size).joinToString(" ").ifBlank { DEFAULT_REQUEST }
    val llm = OpenCodeGo.live(if (DEEPSEEK_FLAG in flags) OpenCodeGo.deepSeekV41Flash else OpenCodeGo.hy4Flash)
    val root = Files.createTempDirectory("projectgen")
    println("> $request")
    println("Project root: $root (model ${llm.model.id}, ${mode.name})")
    val answer =
        OpenCodeGo.executor(apiKey).use { executor ->
            generateProject(
                Llm(executor, llm.model, llm.params),
                root,
                request,
                ::println,
                mode,
            )
        }
    println("Final result: $answer")
    Files.walk(root).use { paths -> paths.sorted().forEach { println("  ${root.relativize(it)}") } }
}
