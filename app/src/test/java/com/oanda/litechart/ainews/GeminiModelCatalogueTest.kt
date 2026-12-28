package com.oanda.litechart.ainews

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiModelCatalogueTest {

    @Test
    fun filtersStrictlyToVerifiedFreeTierModelsSupportingGenerateContent() {
        val raw = """
            {
              "models": [
                {
                  "name": "models/gemini-3.8-flash",
                  "displayName": "Gemini 3.8 Flash",
                  "inputTokenLimit": 1048576,
                  "outputTokenLimit": 65536,
                  "supportedGenerationMethods": ["generateContent", "countTokens"]
                },
                {
                  "name": "models/gemini-3.5-flash-lite",
                  "displayName": "Gemini 3.5 Flash-Lite",
                  "inputTokenLimit": 1048576,
                  "outputTokenLimit": 65536,
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-3.1-flash-lite",
                  "displayName": "Gemini 3.1 Flash-Lite",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-2.5-flash-lite",
                  "displayName": "Gemini 2.5 Flash-Lite",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-2.5-flash",
                  "displayName": "Gemini 2.5 Flash (Deprecated)",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-2.5-pro",
                  "displayName": "Gemini 2.5 Pro",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/gemini-4-argon",
                  "displayName": "Gemini 4 Argon (Paid)",
                  "supportedGenerationMethods": ["generateContent"]
                },
                {
                  "name": "models/text-embedding-004",
                  "displayName": "Text Embedding",
                  "supportedGenerationMethods": ["embedContent"]
                },
                {
                  "name": "models/imagen-3.0-generate-002",
                  "displayName": "Imagen 3",
                  "supportedGenerationMethods": ["predict"]
                }
              ]
            }
        """.trimIndent()

        val filtered = GeminiModelEligibility.parseAndFilterCatalogue(raw)
        assertEquals(4, filtered.size)
        val ids = filtered.map { it.id }.toSet()
        assertTrue(ids.contains("gemini-3.8-flash"))
        assertTrue(ids.contains("gemini-3.5-flash-lite"))
        assertTrue(ids.contains("gemini-3.1-flash-lite"))
        assertTrue(ids.contains("gemini-2.5-flash-lite"))
        // Strictly excluded paid/deprecated/non-text models
        assertFalse(ids.contains("gemini-2.5-flash"))
        assertFalse(ids.contains("gemini-2.5-pro"))
        assertFalse(ids.contains("gemini-4-argon"))
        assertFalse(ids.contains("text-embedding-004"))
        assertFalse(ids.contains("imagen-3.0-generate-002"))

        // Priority picks fast gemini-3.5-flash-lite first when available
        assertEquals("gemini-3.5-flash-lite", GeminiModelEligibility.pickRecommendedFreeModel(filtered)?.id)

        // Roundtrip persistence keeps verified models only
        val serialized = GeminiModelEligibility.serializeCatalogue(filtered, 999L)
        val restored = GeminiModelEligibility.deserializeCatalogue(serialized)
        assertNotNull(restored)
        assertEquals(999L, restored!!.lastRefreshedMs)
        assertEquals(4, restored.models.size)

        // Model without generateContent is excluded even if ID is on allowlist
        val noGen = """{"models":[{"name":"models/gemini-3.5-flash-lite","supportedGenerationMethods":["countTokens"]}]}"""
        assertTrue(GeminiModelEligibility.parseAndFilterCatalogue(noGen).isEmpty())
        assertNull(GeminiModelEligibility.pickRecommendedFreeModel(emptyList()))
    }

    @Test
    fun rejectsPaidAndArbitraryModelIdsInPolicyCheck() {
        assertNull(
            GeminiPolicy.validateOutgoingRequest(
                GeminiPolicy.generateEndpointUrl("gemini-3.5-flash-lite"),
                "gemini-3.5-flash-lite"
            )
        )
        assertNotNull(
            GeminiPolicy.validateOutgoingRequest(
                GeminiPolicy.generateEndpointUrl("gemini-2.5-pro"),
                "gemini-2.5-pro"
            )
        )
        assertNotNull(
            GeminiPolicy.validateOutgoingRequest(
                GeminiPolicy.generateEndpointUrl("custom-arbitrary-model"),
                "custom-arbitrary-model"
            )
        )
        assertNotNull(
            GeminiPolicy.validateOutgoingRequest(
                "https://evil.example.com/v1beta/models/gemini-3.5-flash-lite:generateContent",
                "gemini-3.5-flash-lite"
            )
        )
        // Project availability check prevents calling removed model without silent switch
        assertNotNull(
            GeminiPolicy.validateOutgoingRequest(
                GeminiPolicy.generateEndpointUrl("gemini-2.5-flash-lite"),
                "gemini-2.5-flash-lite",
                projectAvailableIds = setOf("gemini-3.5-flash-lite")
            )
        )
    }
}
