package dev.alessandrojcm.tone

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ToneToolsTest {
    private fun positive(text: String): ToneAnalysis = analyze(text, Tone.POSITIVE)

    private fun negative(text: String): ToneAnalysis = analyze(text, Tone.NEGATIVE)

    private fun neutral(text: String): ToneAnalysis = analyze(text, Tone.NEUTRAL)

    @Test
    fun `positive text scores positive and reports its evidence`() {
        val result = positive("I absolutely love this product, it is fantastic.")
        assertEquals(Tone.POSITIVE, result.tone)
        assertEquals(1.0, result.score)
        assertTrue(result.matched)
        assertEquals(listOf("love", "fantastic"), result.evidence)
    }

    @Test
    fun `negative text scores negative`() {
        val result = negative("The service was terrible and I am angry.")
        assertEquals(1.0, result.score)
        assertTrue(result.matched)
        assertFalse(positive("The service was terrible and I am angry.").matched)
    }

    @Test
    fun `text without sentiment words is neutral`() {
        val result = neutral("It works as expected, nothing special.")
        assertEquals(1.0, result.score)
        assertTrue(result.matched)
        assertFalse(positive("It works as expected, nothing special.").matched)
        assertFalse(negative("It works as expected, nothing special.").matched)
    }

    @Test
    fun `exactly one tool matches a sentence, and a tie between positive and negative is neutral`() {
        val mixed = "I love the screen but I hate the battery."
        assertEquals(listOf(Tone.NEUTRAL), Tone.entries.filter { analyze(mixed, it).matched })
        assertEquals(0.5, positive(mixed).score)
        listOf("I love it.", "I hate it.", "It is blue.").forEach { sentence ->
            assertEquals(1, Tone.entries.count { analyze(sentence, it).matched }, sentence)
        }
    }

    @Test
    fun `empty text scores zero but is matched neutral`() {
        val result = neutral("")
        assertEquals(0.0, result.score)
        assertTrue(result.matched)
    }
}
