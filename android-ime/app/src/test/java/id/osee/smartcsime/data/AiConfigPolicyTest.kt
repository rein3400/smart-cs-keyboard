package id.osee.smartcsime.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AiConfigPolicyTest {

    @Test
    fun blocksSaveWhenOnlineProviderHasBlankModel() {
        for (provider in listOf("openrouter", "gemini", "groq", "openai")) {
            assertFalse("Expected $provider with empty model to be blocked", AiConfigPolicy.canSave(provider, ""))
            assertFalse("Expected $provider with whitespace model to be blocked", AiConfigPolicy.canSave(provider, "   "))
            assertNotNull(AiConfigPolicy.validationError(provider, ""))
        }
    }

    @Test
    fun allowsSaveWhenDeterministicWithEmptyModelOrOnlineWithSelectedModel() {
        assertTrue(AiConfigPolicy.canSave("deterministic", ""))
        assertNull(AiConfigPolicy.validationError("deterministic", ""))

        assertTrue(AiConfigPolicy.canSave("openrouter", "qwen/qwen3-32b:free"))
        assertNull(AiConfigPolicy.validationError("openrouter", "qwen/qwen3-32b:free"))
    }

    @Test
    fun formatsContextAndPricingBadgesCleanly() {
        assertEquals("1M ctx", AiConfigPolicy.formatContextLength(1_048_576))
        assertEquals("128k ctx", AiConfigPolicy.formatContextLength(128_000))
        assertEquals("131k ctx", AiConfigPolicy.formatContextLength(131_072))
        assertEquals("8k ctx", AiConfigPolicy.formatContextLength(8_192))
        assertEquals("", AiConfigPolicy.formatContextLength(0))

        val freeModel = OpenRouterModelItemDto(
            id = "meta-llama/llama-3.3-70b-instruct:free",
            name = "Llama 3.3 70B (free)",
            contextLength = 131_072,
            promptPricePerM = "FREE",
            completionPricePerM = "FREE",
            isFree = true,
        )
        assertEquals("FREE", AiConfigPolicy.formatPricingBadge(freeModel))

        val paidModel = OpenRouterModelItemDto(
            id = "openai/gpt-4.1-mini",
            name = "GPT-4.1 Mini",
            contextLength = 1_048_576,
            promptPricePerM = "$0.40/1M",
            completionPricePerM = "$1.60/1M",
            isFree = false,
        )
        assertEquals("$0.40/1M • $1.60/1M", AiConfigPolicy.formatPricingBadge(paidModel))
    }

    @Test
    fun buildsOpenRouterCatalogUrlWithEncodedQueryParams() {
        val url = AiConfigPolicy.buildOpenRouterModelsUrl(
            baseUrl = "https://smartcs.example.com/",
            q = "qwen :free",
            freeOnly = true,
            limit = 50,
            refresh = true,
        )
        assertEquals("https", url.scheme)
        assertEquals("/api/v1/admin/openrouter/models", url.encodedPath)
        assertEquals("qwen :free", url.queryParameter("q"))
        assertEquals("true", url.queryParameter("free_only"))
        assertEquals("50", url.queryParameter("limit"))
        assertEquals("true", url.queryParameter("refresh"))
    }
}
