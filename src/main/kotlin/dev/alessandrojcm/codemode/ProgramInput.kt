package dev.alessandrojcm.codemode

import ai.koog.agents.core.agent.context.AIAgentContext
import ai.koog.serialization.TypeToken
import ai.koog.serialization.typeToken
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.serializer

/**
 * A value a [CodeModeTool]'s programs read as `inputs.<name>`, so that data the agent already holds, such as a
 * document, a list of ids or an earlier result, reaches a program without the LLM copying it into the program's source.
 * Copied text is billed as output tokens, and the LLM can drop, change or misquote it on the way.
 *
 * Make one with the [ProgramInput] function, which computes the value from the agent's context at each call of the
 * code-mode tool, as JSON:
 *
 * ```kotlin
 * val sentences = ProgramInput<List<String>>("sentences", "The document's sentences, in order.") { context ->
 *     sentencesOf(context.agentInput<String>())
 * }
 * val codeMode = CodeModeTool(tools, inputs = listOf(sentences))
 * ```
 *
 * The code-mode tool's description lists each input as `inputs.<name>: <type> // <description>`, and tells the LLM to
 * read the inputs rather than write their values into the program. `inputs` is a read-only global; a program with no
 * inputs has none.
 *
 * In a durable program run the inputs are part of the program hash: running a journaled run again with other input
 * values fails with [ProgramMismatchException][dev.alessandrojcm.codemode.durable.ProgramMismatchException], so the
 * value must be the same on every attempt, as one computed from the agent's input or from a checkpointed node's output
 * is.
 *
 * @property name the input's name, a JavaScript identifier: the program reads `inputs.<name>`.
 * @property description what the value is, as the LLM reads it.
 * @property type the value's type as TypeScript, from its serializer, as tools' results are described.
 */
public class ProgramInput
    @PublishedApi
    internal constructor(
        public val name: String,
        public val description: String,
        public val type: String,
        private val value: suspend (AIAgentContext) -> JsonElement,
    ) {
        init {
            require(IDENTIFIER.matches(name)) { "A program input's name must be a JavaScript identifier, was '$name'" }
        }

        /** The value in [context], as JSON. */
        internal suspend fun valueIn(context: AIAgentContext): JsonElement = value(context)

        override fun toString(): String = "ProgramInput($name: $type)"

        @PublishedApi
        internal companion object {
            private val IDENTIFIER = Regex("""[A-Za-z_$][\w$]*""")

            /** The JSON a value becomes: Koog's default, as tools' results are encoded and described. */
            private val json: Json = Json

            /** An input whose value [value] computes as a [T], encoded with [serializer]. */
            @PublishedApi
            internal fun <T> of(
                name: String,
                description: String,
                type: TypeToken,
                serializer: KSerializer<T>,
                value: suspend (AIAgentContext) -> T,
            ): ProgramInput =
                ProgramInput(name, description, type.typeScript()) { context ->
                    json.encodeToJsonElement(serializer, value(context))
                }
        }
    }

/**
 * A [ProgramInput] named [name] whose value [value] computes from the agent's context each time the code-mode tool is
 * called, encoded as JSON with [T]'s serializer. [description] says what it is, for the LLM.
 */
public inline fun <reified T> ProgramInput(
    name: String,
    description: String,
    noinline value: suspend (AIAgentContext) -> T,
): ProgramInput = ProgramInput.of(name, description, typeToken<T>(), serializer<T>(), value)

/** The inputs' values in [context], by name, as a program sees them under `inputs`; `null` if there are none. */
internal suspend fun List<ProgramInput>.valuesIn(context: AIAgentContext): JsonObject? =
    if (isEmpty()) null else JsonObject(associate { it.name to it.valueIn(context) })
