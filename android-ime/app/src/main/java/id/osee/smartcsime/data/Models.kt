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
