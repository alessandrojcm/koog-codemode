package dev.alessandrojcm.customsubgraph

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveRunTest {
    @Test
    fun `a summary that states the researched facts, in any words and case, uses the research`() {
        assertTrue(
            usesResearch(
                "The field was named at the 1956 Dartmouth workshop. Funding cuts brought two AI Winters, and the " +
                    "Transformer now underlies large language models.",
            ),
        )
        assertTrue(usesResearch("SINCE 1956, AI HAS SEEN WINTERS AND A DEEP LEARNING BOOM SPARKED BY ALEXNET."))
    }

    @Test
    fun `a summary written without the research doesn't use it`() {
        assertFalse(
            usesResearch(
                "Artificial intelligence has a long history of ambitious goals, setbacks and breakthroughs, and " +
                    "today it powers many everyday applications.",
            ),
        )
    }

    @Test
    fun `a summary missing one of the researched facts doesn't use the research`() {
        // No winter.
        assertFalse(usesResearch("From the 1956 Dartmouth workshop to deep learning, AI has grown steadily."))
        // No founding.
        assertFalse(usesResearch("After two AI winters, deep learning revived the field."))
        // No deep learning era.
        assertFalse(usesResearch("Since the Dartmouth workshop, AI has lived through two winters."))
    }
}
