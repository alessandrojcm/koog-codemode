package dev.alessandrojcm.examples.support

import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.params.LLMParams

/** A model on OpenCode Go, the parameters live runs send it, and its list [price]. */
class GoModel(
    val model: LLModel,
    val params: LLMParams,
    val price: Price,
)

/**
 * A model's list price in USD per million tokens (GET https://opencode.ai/inference/go/v1/models, 2026-12-19). Input is
 * priced uncached: Koog's token counts don't say how much of it the provider served from its cache, so a cost is an
 * upper bound.
 */
class Price(
    val inputUsdPerMillion: Double,
    val outputUsdPerMillion: Double,
) {
    /** What [inputTokens] and [outputTokens] cost at this price, in USD. */
    fun usd(
        inputTokens: Long,
        outputTokens: Long,
    ): Double = (inputTokens * inputUsdPerMillion + outputTokens * outputUsdPerMillion) / TOKENS_PER_MILLION

    private companion object {
        const val TOKENS_PER_MILLION = 1_000_000.0
    }
}
