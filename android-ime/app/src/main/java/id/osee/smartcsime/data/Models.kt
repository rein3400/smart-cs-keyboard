package id.osee.smartcsime.data

import com.google.gson.annotations.SerializedName

data class LocalFaq(
    val id: String,
    val shortcut: String,
    val category: String,
    val title: String,
    @SerializedName("answer_text") val answerText: String,
    val version: Long,
    @SerializedName("is_deleted") val isDeleted: Boolean = false,
)

data class VoicePersonaDto(
    val id: String,
    val code: String,
    val label: String,
    val provider: String,
    @SerializedName("badge_color_hex") val badgeColorHex: String,
)

data class UserPublicDto(
    val id: String,
    val email: String,
    @SerializedName("full_name") val fullName: String,
    val role: String,
    @SerializedName("brand_id") val brandId: String,
    @SerializedName("brand_slug") val brandSlug: String,
    @SerializedName("brand_name") val brandName: String,
)

data class LoginResponseDto(
    @SerializedName("access_token") val accessToken: String,
    @SerializedName("refresh_token") val refreshToken: String,
    @SerializedName("expires_in") val expiresIn: Int,
    val user: UserPublicDto,
)

data class BootstrapSyncDto(
    @SerializedName("server_version") val serverVersion: Long,
    val faqs: List<LocalFaq>,
    val personas: List<VoicePersonaDto>,
    @SerializedName("allowed_packages") val allowedPackages: List<String>,
)

data class RecallCandidateDto(
    @SerializedName("faq_id") val faqId: String,
    val shortcut: String,
    val category: String,
    val title: String,
    @SerializedName("answer_text") val answerText: String,
    val score: Double,
    @SerializedName("match_reason") val matchReason: String,
)

data class RecallResponseDto(
    @SerializedName("latency_ms") val latencyMs: Int,
    val candidates: List<RecallCandidateDto>,
)

data class HumanizeResponseDto(
    @SerializedName("rewritten_text") val rewrittenText: String,
    val tone: String,
    val provider: String,
    @SerializedName("latency_ms") val latencyMs: Int,
)

data class ChatTurnDto(
    val role: String,
    val text: String,
)

data class SuggestedReplyDto(
    val style: String,
    val label: String,
    val text: String,
    @SerializedName("faq_id") val faqId: String? = null,
)

data class MatchedFaqSummaryDto(
    @SerializedName("faq_id") val faqId: String,
    val shortcut: String,
    val category: String,
    val title: String,
    val score: Double,
)

data class AiSuggestResponseDto(
    val suggestions: List<SuggestedReplyDto>,
    @SerializedName("matched_faqs") val matchedFaqs: List<MatchedFaqSummaryDto> = emptyList(),
    @SerializedName("handover_flag") val handoverFlag: Boolean = false,
    @SerializedName("handover_reason") val handoverReason: String? = null,
    val provider: String,
    val model: String? = null,
    @SerializedName("latency_ms") val latencyMs: Int,
)

data class AiConfigDto(
    val provider: String,
    val model: String,
    @SerializedName("has_api_key") val hasApiKey: Boolean,
    @SerializedName("api_key_masked") val apiKeyMasked: String = "",
    @SerializedName("base_url") val baseUrl: String = "",
    val temperature: Double = 0.35,
    @SerializedName("default_greeting") val defaultGreeting: String = "Halo Kak",
    @SerializedName("system_prompt_rules") val systemPromptRules: String = "",
)

data class OpenRouterModelItemDto(
    val id: String,
    val name: String,
    @SerializedName("context_length") val contextLength: Int = 0,
    @SerializedName("prompt_price_per_m") val promptPricePerM: String = "",
    @SerializedName("completion_price_per_m") val completionPricePerM: String = "",
    @SerializedName("is_free") val isFree: Boolean = false,
)

data class OpenRouterModelsResponseDto(
    val models: List<OpenRouterModelItemDto> = emptyList(),
    val error: String? = null,
)

data class TtsResponseDto(
    @SerializedName("audio_id") val audioId: String,
    @SerializedName("download_url") val downloadUrl: String,
    @SerializedName("mime_type") val mimeType: String,
    @SerializedName("duration_ms") val durationMs: Int,
    @SerializedName("normalized_text") val normalizedText: String,
    val provider: String,
    @SerializedName("cache_hit") val cacheHit: Boolean,
    @SerializedName("latency_ms") val latencyMs: Int,
    @SerializedName("cleaned_transcript") val cleanedTranscript: String? = null,
)

data class ActiveConversationDto(
    @SerializedName("external_conv_id") val externalConvId: String,
    @SerializedName("contact_name") val contactName: String,
    @SerializedName("phone_masked") val phoneMasked: String,
    @SerializedName("last_snippet") val lastSnippet: String,
    @SerializedName("last_inbound_at") val lastInboundAt: String,
)

data class ActiveConversationsResponseDto(
    val conversations: List<ActiveConversationDto>,
)

data class SendVoiceResponseDto(
    val status: String,
    val channel: String?,
    @SerializedName("voice_flag") val voiceFlag: Boolean,
    @SerializedName("provider_message_id") val providerMessageId: String?,
)
