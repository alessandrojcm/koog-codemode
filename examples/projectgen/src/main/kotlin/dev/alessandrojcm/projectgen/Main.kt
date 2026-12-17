package dev.alessandrojcm.projectgen

import dev.alessandrojcm.examples.support.OpenCodeGo
import java.nio.file.Files
import java.util.UUID

/** Koog's example's suggestion, shortened. */
private const val DEFAULT_REQUEST = "A Kotlin command-line hello-world app built with Gradle (Kotlin DSL)."

/** Uses DeepSeek V4.1 Flash instead of Hy4 Flash, for when Koog can't handle Hy4 Flash's responses. */
private const val DEEPSEEK_FLAG = "--deepseek"

suspend fun main(args: Array<String>) {
    val apiKey = OpenCodeGo.apiKey()
    val deepSeek = args.firstOrNull() == DEEPSEEK_FLAG
    val request = args.drop(if (deepSeek) 1 else 0).joinToString(" ").ifBlank { DEFAULT_REQUEST }
    val (model, params) =
        if (deepSeek) {
            OpenCodeGo.deepSeekV41Flash to OpenCodeGo.params
        } else {
            OpenCodeGo.hy4Flash to OpenCodeGo.defaultReasoningParams
        }
    val root = Files.createTempDirectory("projectgen")
    println("> $request")
    println("Project root: $root (model ${model.id})")
    val answer =
        OpenCodeGo.executor(apiKey).use { executor ->
            generateProject(Llm(executor, model, params), root, request, "projectgen-${UUID.randomUUID()}", ::println)
        }
    println("Final result: $answer")
    Files.walk(root).use { paths -> paths.sorted().forEach { println("  ${root.relativize(it)}") } }
}
