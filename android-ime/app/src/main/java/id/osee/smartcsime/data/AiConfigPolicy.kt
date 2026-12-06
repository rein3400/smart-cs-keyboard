package id.osee.smartcsime.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl

/**
 * Pure policy & formatting helpers for Admin AI Provider configuration and live OpenRouter
 * model catalog discovery. Enforces "choose your own model" with zero silent hardcoded default.
 */
object AiConfigPolicy {
    fun canSave(provider: String, model: String): Boolean {
        val normProvider = provider.trim().lowercase()
        if (normProvider == "deterministic") return true
        return model.trim().isNotEmpty()
    }

    fun validationError(provider: String, model: String): String? {
        if (canSave(provider, model)) return null
        return "Model wajib dipilih dulu untuk provider ${provider.trim().uppercase()} (buka katalog OpenRouter atau ketik slug model)."
    }

    fun formatContextLength(contextLength: Int): String {
        if (contextLength <= 0) return ""
        if (contextLength >= 1_000_000) return "${contextLength / 1_000_000}M ctx"
        if (contextLength >= 1_000) return "${contextLength / 1_000}k ctx"
        return "$contextLength ctx"
    }

    fun formatPricingBadge(item: OpenRouterModelItemDto): String {
        if (item.isFree) return "FREE"
        val prompt = item.promptPricePerM.trim()
        val completion = item.completionPricePerM.trim()
        return when {
            prompt.isNotEmpty() && completion.isNotEmpty() -> "$prompt • $completion"
            prompt.isNotEmpty() -> prompt
            completion.isNotEmpty() -> completion
            else -> ""
        }
    }

    fun buildOpenRouterModelsUrl(
        baseUrl: String,
        q: String = "",
        freeOnly: Boolean = false,
        limit: Int = 80,
        refresh: Boolean = false,
    ): HttpUrl {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val builder = "$cleanBase/api/v1/admin/openrouter/models".toHttpUrl().newBuilder()
            .addQueryParameter("limit", limit.coerceIn(1, 200).toString())
        val trimmedQ = q.trim()
        if (trimmedQ.isNotEmpty()) {
            builder.addQueryParameter("q", trimmedQ)
        }
        if (freeOnly) {
            builder.addQueryParameter("free_only", "true")
        }
        if (refresh) {
            builder.addQueryParameter("refresh", "true")
        }
        return builder.build()
    }
}
