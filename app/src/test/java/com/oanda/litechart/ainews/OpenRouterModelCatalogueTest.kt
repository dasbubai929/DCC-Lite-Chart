package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenRouterModelCatalogueTest {

    @Test
    fun filtersStrictlyToVerifiedZeroPriceFreeTextModels() {
        val raw = """
            {
              "data": [
                {
                  "id": "meta-llama/llama-3.3-70b-instruct:free",
                  "name": "Llama 3.3 70B (free)",
                  "context_length": 131072,
                  "pricing": { "prompt": "0", "completion": "0" },
                  "architecture": { "input_modalities": ["text"], "output_modalities": ["text"] }
                },
                {
                  "id": "google/gemma-3-27b-it:free",
                  "name": "Gemma 3 27B",
                  "context_length": 65536,
                  "pricing": { "prompt": "0.00000", "completion": "0.0" },
                  "architecture": { "modality": "text+image->text" }
                },
                {
                  "id": "fake/named-free-but-paid",
                  "name": "Super Free Model",
                  "pricing": { "prompt": "0", "completion": "0" }
                },
                {
                  "id": "vendor/nonzero-price:free",
                  "name": "Nonzero Free",
                  "pricing": { "prompt": "0.000001", "completion": "0" }
                },
                {
                  "id": "vendor/missing-pricing:free",
                  "name": "Missing Pricing"
                },
                {
                  "id": "vendor/malformed-pricing:free",
                  "name": "Malformed Pricing",
                  "pricing": { "prompt": "unknown", "completion": "0" }
                },
                {
                  "id": "vendor/image-only:free",
                  "name": "Image Generator",
                  "pricing": { "prompt": "0", "completion": "0" },
                  "architecture": { "input_modalities": ["text"], "output_modalities": ["image"] }
                },
                {
                  "id": "openrouter/auto",
                  "name": "Auto Router",
                  "pricing": { "prompt": "0", "completion": "0" }
                },
                {
                  "id": "openrouter/free",
                  "name": "Free Models Router",
                  "pricing": { "prompt": "0", "completion": "0" }
                },
                {
                  "id": "openai/gpt-4o",
                  "name": "GPT-4o",
                  "pricing": { "prompt": "0.000005", "completion": "0.000015" }
                }
              ]
            }
        """.trimIndent()

        val models = OpenRouterModelValidator.parseAndFilterCatalogue(raw)
        assertEquals(2, models.size)
        val ids = models.map { it.id }.toSet()
        assertTrue(ids.contains("meta-llama/llama-3.3-70b-instruct:free"))
        assertTrue(ids.contains("google/gemma-3-27b-it:free"))
        assertFalse(ids.contains("fake/named-free-but-paid"))
        assertFalse(ids.contains("vendor/nonzero-price:free"))
        assertFalse(ids.contains("vendor/missing-pricing:free"))
        assertFalse(ids.contains("vendor/malformed-pricing:free"))
        assertFalse(ids.contains("vendor/image-only:free"))
        assertFalse(ids.contains("openrouter/auto"))
        assertFalse(ids.contains("openrouter/free"))
        assertFalse(ids.contains("openai/gpt-4o"))

        // Roundtrip persistence serialization preserves verified models
        val serialized = OpenRouterModelValidator.serializeCatalogue(models, 123456L)
        val restored = OpenRouterModelValidator.deserializeCatalogue(serialized)
        assertNotNull(restored)
        assertEquals(123456L, restored!!.lastRefreshedMs)
        assertEquals(2, restored.models.size)

        // Removed model cannot pass verifiedFreeIds check
        assertFalse(
            OpenRouterPolicy.isAllowedModelId(
                "removed/model:free",
                verifiedFreeIds = ids
            )
        )
        assertTrue(
            OpenRouterPolicy.isAllowedModelId(
                "meta-llama/llama-3.3-70b-instruct:free",
                verifiedFreeIds = ids
            )
        )
    }
}
