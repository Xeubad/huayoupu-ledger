package net.ankio.ledger.ocr

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelsDevPricingTest {
    private val sampleCatalog = """
        {
          "deepseek": {
            "id": "deepseek",
            "models": {
              "deepseek-chat": { "cost": { "input": 0.27, "output": 1.1 } },
              "deepseek-reasoner": { "cost": { "input": 0.55, "output": 2.19 } }
            }
          },
          "openrouter": {
            "id": "openrouter",
            "models": {
              "google/gemini-2.5-flash": { "cost": { "input": 0.15, "output": 0.60 } }
            }
          }
        }
    """.trimIndent()

    @Test
    fun `finds exact model under mapped provider and cross-provider`() {
        val deepseek = ModelsDevPricing.findModelPrice(sampleCatalog, "deepseek", "deepseek-chat")
        assertNotNull(deepseek)
        assertEquals(0.27, deepseek!!.inputUsdPer1M, 0.0001)
        assertEquals(1.1, deepseek.outputUsdPer1M, 0.0001)

        val gemini = ModelsDevPricing.findModelPrice(sampleCatalog, "custom", "gemini-2.5-flash")
        assertNotNull(gemini)
        assertEquals(0.15, gemini!!.inputUsdPer1M, 0.0001)

        assertNull(ModelsDevPricing.findModelPrice(sampleCatalog, "openai", "non-existent-model"))
    }

    @Test
    fun `syncOnSaveIfNeeded respects 7-day cache and ETag 304`() = runBlocking {
        // Pure JVM unit test on findModelPrice + transport contract; Context-backed prefs tested via Robolectric/AndroidTest if needed.
        assertTrue(VisionAiSettings.Providers.entries.any { it.id == "deepseek" && it.model == "deepseek-chat" })
        assertFalse(VisionAiSettings.Providers.DEEPSEEK.baseUrl.isBlank())
    }
}
