package net.ankio.ledger.ocr

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiTokenUsageTest {
    @Test fun extractsStandardOpenAiUsage() {
        val raw = JSONObject("""{"usage":{"prompt_tokens":120,"completion_tokens":45,"total_tokens":165}}""")
        val sample = extractAiTokenUsage(raw, fallbackPromptChars = 300, fallbackCompletionChars = 100)
        assertNotNull(sample)
        assertEquals(120L, sample!!.promptTokens)
        assertEquals(45L, sample.completionTokens)
        assertEquals(165L, sample.totalTokens)
        assertFalse(sample.estimated)
    }

    @Test fun extractsAlternativeInputOutputUsageAndComputesTotal() {
        val raw = JSONObject("""{"usage":{"input_tokens":80,"output_tokens":20}}""")
        val sample = extractAiTokenUsage(raw)
        assertNotNull(sample)
        assertEquals(80L, sample!!.promptTokens)
        assertEquals(20L, sample.completionTokens)
        assertEquals(100L, sample.totalTokens)
        assertFalse(sample.estimated)
    }

    @Test fun fallsBackToConservativeEstimateWhenUsageIsMissing() {
        val raw = JSONObject("""{"choices":[{"message":{"content":"ok"}}]}""")
        val sample = extractAiTokenUsage(raw, fallbackPromptChars = 90, fallbackCompletionChars = 30, imageCount = 1)
        assertNotNull(sample)
        assertTrue(sample!!.estimated)
        assertEquals(795L, sample.promptTokens)
        assertEquals(10L, sample.completionTokens)
        assertEquals(805L, sample.totalTokens)
    }

    @Test fun returnsNullWhenNoUsageAndNoFallbackContent() {
        assertNull(extractAiTokenUsage(JSONObject("{}")))
    }
}
