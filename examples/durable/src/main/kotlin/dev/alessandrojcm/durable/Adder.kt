package dev.alessandrojcm.durable

import ai.koog.agents.core.tools.ToolBase
import ai.koog.agents.core.tools.ToolCallMetadata
import ai.koog.agents.core.tools.annotations.LLMDescription
import ai.koog.serialization.typeToken
import dev.alessandrojcm.codemode.CodeModeTool
import kotlinx.serialization.Serializable

/**
 * The example's one tool, `add`. It stands for a tool with an effect: it reads its call key, which a durable program
 * run keeps the same when a recovery makes the call again, and hands it to [onCall] with the arguments before
 * answering. A real tool would apply its effect at most once per call key; this one lets the caller watch.
 *
 * Reading the call key needs a [ToolBase]: Koog's other tool kinds don't receive the call's metadata.
 */
class Adder(
    private val onCall: suspend (Call) -> Unit = {},
) : ToolBase<Adder.Args, Int>(typeToken<Args>(), typeToken<Int>(), "add", "Adds two integers.") {
    /** `add`'s arguments. */
    @Serializable
    data class Args(
        @property:LLMDescription("The first addend.")
        val a: Int,
        @property:LLMDescription("The second addend.")
        val b: Int,
    )

    /** One execution of `add`: its call key, the same for every execution of one call, and its arguments. */
    data class Call(
        val callKey: String,
        val args: Args,
    )

    override suspend fun execute(
        args: Args,
        metadata: ToolCallMetadata,
    ): Int {
        val callKey =
            checkNotNull(metadata[CodeModeTool.CALL_KEY] as? String) {
                "add runs only in a code-mode program, which gives each call a call key"
            }
        onCall(Call(callKey, args))
        return args.a + args.b
    }
}
