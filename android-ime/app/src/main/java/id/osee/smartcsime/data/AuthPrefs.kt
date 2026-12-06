package id.osee.smartcsime.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken

class AuthPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("smart_cs_auth_prefs", Context.MODE_PRIVATE)
    private val gson = Gson()

    var baseUrl: String
        get() = prefs.getString("base_url", "http://10.0.2.2:8000") ?: "http://10.0.2.2:8000"
        set(v) = prefs.edit().putString("base_url", v.trim().trimEnd('/')).apply()

    var accessToken: String?
        get() = prefs.getString("access_token", null)
        set(v) = prefs.edit().putString("access_token", v).apply()

    var refreshToken: String?
        get() = prefs.getString("refresh_token", null)
        set(v) = prefs.edit().putString("refresh_token", v).apply()

    var userName: String
        get() = prefs.getString("user_name", "CS OSEE") ?: "CS OSEE"
        set(v) = prefs.edit().putString("user_name", v).apply()

    var userEmail: String
        get() = prefs.getString("user_email", "") ?: ""
        set(v) = prefs.edit().putString("user_email", v).apply()

    var userRole: String
        get() = prefs.getString("user_role", "cs") ?: "cs"
        set(v) = prefs.edit().putString("user_role", v).apply()

    var syncVersion: Long
        get() = prefs.getLong("sync_version", 0L)
        set(v) = prefs.edit().putLong("sync_version", v).apply()

    var activePersonaId: String?
        get() = prefs.getString("active_persona_id", null)
        set(v) = prefs.edit().putString("active_persona_id", v).apply()

    fun getPersonas(): List<VoicePersonaDto> {
        val raw = prefs.getString("personas_json", null) ?: return emptyList()
        return runCatching {
            val type = object : TypeToken<List<VoicePersonaDto>>() {}.type
            gson.fromJson<List<VoicePersonaDto>>(raw, type) ?: emptyList()
        }.getOrDefault(emptyList())
    }

    fun savePersonas(list: List<VoicePersonaDto>) {
        prefs.edit().putString("personas_json", gson.toJson(list)).apply()
        if (activePersonaId == null && list.isNotEmpty()) {
            activePersonaId = list.first().id
        }
    }

    fun getAllowedPackages(): Set<String> {
        return prefs.getStringSet(
            "allowed_packages",
            setOf(
                "com.whatsapp",
                "com.whatsapp.w4b",
                "com.instagram.android",
                "org.telegram.messenger",
                "com.facebook.orca",
                "one.anychat.app",
                "com.anychat.app",
                "id.osee.smartcsime",
            ),
        ) ?: emptySet()
    }

    fun saveAllowedPackages(pkgs: Collection<String>) {
        prefs.edit().putStringSet("allowed_packages", pkgs.toSet()).apply()
    }

    fun isLoggedIn(): Boolean = !accessToken.isNullOrBlank()

    fun wipeSession() {
        prefs.edit()
            .remove("access_token")
            .remove("refresh_token")
            .remove("user_role")
            .remove("sync_version")
            .remove("personas_json")
            .remove("active_persona_id")
            .apply()
    }
}
