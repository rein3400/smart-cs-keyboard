package id.osee.smartcsime.data

import com.google.gson.Gson
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class TokenRevokedException : IOException("TOKEN_REVOKED")

class ApiClient(
    private val prefs: AuthPrefs,
    private val onRevoked: () -> Unit = {},
) {
    private val gson = Gson()
    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .writeTimeout(25, TimeUnit.SECONDS)
        .build()

    fun healthCheck(): String {
        val t0 = System.currentTimeMillis()
        val req = Request.Builder().url("${prefs.baseUrl}/healthz").get().build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
            val ms = System.currentTimeMillis() - t0
            return "Terhubung (${ms} ms) • $txt"
        }
    }

    fun login(email: String, password: String): LoginResponseDto {
        val body = gson.toJson(mapOf("email" to email, "password" to password)).toRequestBody(jsonMedia)
        val req = Request.Builder().url("${prefs.baseUrl}/api/v1/auth/login").post(body).build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IOException("Login gagal (${resp.code}): $txt")
            val dto = gson.fromJson(txt, LoginResponseDto::class.java)
            prefs.accessToken = dto.accessToken
            prefs.refreshToken = dto.refreshToken
            prefs.userName = dto.user.fullName
            prefs.userEmail = dto.user.email
            prefs.userRole = dto.user.role
            return dto
        }
    }

    private fun executeAuthed(requestBuilder: Request.Builder, retryOn401: Boolean = true): String {
        val token = prefs.accessToken ?: throw IOException("Belum login")
        val req = requestBuilder.header("Authorization", "Bearer $token").build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (resp.code == 401) {
                if (txt.contains("TOKEN_REVOKED")) {
                    prefs.wipeSession()
                    onRevoked()
                    throw TokenRevokedException()
                }
                if (retryOn401 && tryRefreshToken()) {
                    return executeAuthed(requestBuilder, retryOn401 = false)
                }
                throw IOException("Sesi habis (401)")
            }
            if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: $txt")
            return txt
        }
    }

    private fun tryRefreshToken(): Boolean {
        val ref = prefs.refreshToken ?: return false
        val body = gson.toJson(mapOf("refresh_token" to ref)).toRequestBody(jsonMedia)
        val req = Request.Builder().url("${prefs.baseUrl}/api/v1/auth/refresh").post(body).build()
        http.newCall(req).execute().use { resp ->
            val txt = resp.body?.string().orEmpty()
            if (resp.code == 401 && txt.contains("TOKEN_REVOKED")) {
                prefs.wipeSession()
                onRevoked()
                return false
            }
            if (!resp.isSuccessful) return false
            val dto = gson.fromJson(txt, LoginResponseDto::class.java)
            prefs.accessToken = dto.accessToken
            prefs.refreshToken = dto.refreshToken
            return true
        }
    }

    fun syncBootstrap(sinceVersion: Long): BootstrapSyncDto {
        val txt = executeAuthed(
            Request.Builder().url("${prefs.baseUrl}/api/v1/sync/bootstrap?since_version=$sinceVersion").get()
        )
        val dto = gson.fromJson(txt, BootstrapSyncDto::class.java)
        prefs.syncVersion = dto.serverVersion
        prefs.savePersonas(dto.personas)
        prefs.saveAllowedPackages(dto.allowedPackages)
        return dto
    }

    fun recall(query: String, topK: Int = 3): RecallResponseDto {
        val body = gson.toJson(mapOf("query" to query, "top_k" to topK)).toRequestBody(jsonMedia)
        val txt = executeAuthed(Request.Builder().url("${prefs.baseUrl}/api/v1/recall").post(body))
        return gson.fromJson(txt, RecallResponseDto::class.java)
    }

    fun humanize(draftText: String, tone: String): HumanizeResponseDto {
        val body = gson.toJson(mapOf("draft_text" to draftText, "tone" to tone)).toRequestBody(jsonMedia)
        val txt = executeAuthed(Request.Builder().url("${prefs.baseUrl}/api/v1/draft/humanize").post(body))
        return gson.fromJson(txt, HumanizeResponseDto::class.java)
    }

    fun suggestReplies(
        messages: List<ChatTurnDto>,
        csDraft: String? = null,
        source: String = "accessibility",
        maxSuggestions: Int = 3,
    ): AiSuggestResponseDto {
        val payload = mutableMapOf<String, Any>(
            "messages" to messages,
            "source" to source,
            "max_suggestions" to maxSuggestions,
        )
        if (!csDraft.isNullOrBlank()) {
            payload["cs_draft"] = csDraft.trim()
        }
        val body = gson.toJson(payload).toRequestBody(jsonMedia)
        val txt = executeAuthed(Request.Builder().url("${prefs.baseUrl}/api/v1/ai/suggest").post(body))
        return gson.fromJson(txt, AiSuggestResponseDto::class.java)
    }

    fun getAiConfig(): AiConfigDto {
        val txt = executeAuthed(Request.Builder().url("${prefs.baseUrl}/api/v1/admin/ai-config").get())
        return gson.fromJson(txt, AiConfigDto::class.java)
    }

    fun updateAiConfig(
        provider: String,
        model: String,
        apiKey: String? = null,
        clearApiKey: Boolean = false,
    ): AiConfigDto {
        val payload = mutableMapOf<String, Any>(
            "provider" to provider,
            "model" to model,
            "clear_api_key" to clearApiKey,
        )
        if (!apiKey.isNullOrBlank()) {
            payload["api_key"] = apiKey.trim()
        }
        val body = gson.toJson(payload).toRequestBody(jsonMedia)
        val txt = executeAuthed(Request.Builder().url("${prefs.baseUrl}/api/v1/admin/ai-config").put(body))
        return gson.fromJson(txt, AiConfigDto::class.java)
    }

    fun listOpenRouterModels(
        q: String = "",
        freeOnly: Boolean = false,
        limit: Int = 80,
        refresh: Boolean = false,
    ): OpenRouterModelsResponseDto {
        val url = AiConfigPolicy.buildOpenRouterModelsUrl(
            baseUrl = prefs.baseUrl,
            q = q,
            freeOnly = freeOnly,
            limit = limit,
            refresh = refresh,
        )
        val txt = executeAuthed(Request.Builder().url(url).get())
        return gson.fromJson(txt, OpenRouterModelsResponseDto::class.java)
    }

    fun synthesizeTts(text: String, personaId: String?, faqId: String? = null): TtsResponseDto {
        val payload = mutableMapOf<String, Any>("text" to text)
        if (!personaId.isNullOrBlank()) payload["persona_id"] = personaId
        if (!faqId.isNullOrBlank()) payload["faq_id"] = faqId
        val body = gson.toJson(payload).toRequestBody(jsonMedia)
        val txt = executeAuthed(Request.Builder().url("${prefs.baseUrl}/api/v1/voice/tts").post(body))
        return gson.fromJson(txt, TtsResponseDto::class.java)
    }

    fun sttToTts(audioFile: File, personaId: String?): TtsResponseDto {
        val mp = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("clean_fillers", "true")
            .addFormDataPart("file", audioFile.name, audioFile.asRequestBody("audio/mp4".toMediaType()))
        if (!personaId.isNullOrBlank()) mp.addFormDataPart("persona_id", personaId)
        val txt = executeAuthed(
            Request.Builder().url("${prefs.baseUrl}/api/v1/voice/stt-to-tts").post(mp.build())
        )
        return gson.fromJson(txt, TtsResponseDto::class.java)
    }

    fun downloadAudio(downloadPath: String, targetFile: File): File {
        val fullUrl = if (downloadPath.startsWith("http")) downloadPath else "${prefs.baseUrl}$downloadPath"
        val req = Request.Builder().url(fullUrl).get().build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("Gagal unduh audio (${resp.code})")
            targetFile.parentFile?.mkdirs()
            targetFile.writeBytes(resp.body?.bytes() ?: ByteArray(0))
            return targetFile
        }
    }

    fun listActiveConversations(limit: Int = 5): List<ActiveConversationDto> {
        val txt = executeAuthed(
            Request.Builder().url("${prefs.baseUrl}/api/v1/integrations/anychat/conversations?limit=$limit").get()
        )
        return gson.fromJson(txt, ActiveConversationsResponseDto::class.java).conversations
    }

    fun sendVoiceDirect(audioId: String, externalConvId: String): SendVoiceResponseDto {
        val body = gson.toJson(
            mapOf("audio_id" to audioId, "external_conv_id" to externalConvId)
        ).toRequestBody(jsonMedia)
        val txt = executeAuthed(
            Request.Builder().url("${prefs.baseUrl}/api/v1/integrations/anychat/send-voice").post(body)
        )
        return gson.fromJson(txt, SendVoiceResponseDto::class.java)
    }
}
