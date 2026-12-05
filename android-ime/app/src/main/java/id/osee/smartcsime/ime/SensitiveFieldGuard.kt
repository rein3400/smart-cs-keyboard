package id.osee.smartcsime.ime

import android.view.inputmethod.EditorInfo

data class EditorSnapshot(
    val inputType: Int,
    val imeOptions: Int,
    val packageName: String?,
    val hintText: String? = null,
)

/**
 * Mandatory zero-leak guard: disables AI recall, clipboard reads, and telemetry on
 * any password, PIN, OTP, credit-card, incognito, or non-whitelisted app (e.g. mobile banking).
 */
object SensitiveFieldGuard {
    private const val TYPE_MASK_CLASS = 0x0000000f
    private const val TYPE_MASK_VARIATION = 0x00000ff0
    private const val TYPE_CLASS_TEXT = 0x00000001
    private const val TYPE_CLASS_NUMBER = 0x00000002
    private const val TYPE_TEXT_VARIATION_PASSWORD = 0x00000080
    private const val TYPE_TEXT_VARIATION_VISIBLE_PASSWORD = 0x00000090
    private const val TYPE_TEXT_VARIATION_WEB_PASSWORD = 0x000000e0
    private const val TYPE_NUMBER_VARIATION_PASSWORD = 0x00000010
    private const val IME_FLAG_NO_PERSONALIZED_LEARNING = 0x01000000

    private val sensitiveHintKeywords = listOf(
        "password",
        "sandi",
        "pin",
        "otp",
        "cvv",
        "card number",
        "nomor kartu",
        "passcode",
        "m-pin",
        "mpin",
    )

    fun fromEditorInfo(info: EditorInfo?): EditorSnapshot? {
        if (info == null) return null
        return EditorSnapshot(
            inputType = info.inputType,
            imeOptions = info.imeOptions,
            packageName = info.packageName,
            hintText = info.hintText?.toString(),
        )
    }

    fun isSensitive(snapshot: EditorSnapshot?): Boolean {
        if (snapshot == null) return true
        val inputClass = snapshot.inputType and TYPE_MASK_CLASS
        val variation = snapshot.inputType and TYPE_MASK_VARIATION

        val isPassword = when (inputClass) {
            TYPE_CLASS_TEXT -> variation == TYPE_TEXT_VARIATION_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == TYPE_TEXT_VARIATION_WEB_PASSWORD
            TYPE_CLASS_NUMBER -> variation == TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
        if (isPassword) return true

        if ((snapshot.imeOptions and IME_FLAG_NO_PERSONALIZED_LEARNING) != 0) return true

        val hintLower = (snapshot.hintText ?: "").lowercase()
        if (hintLower.isNotEmpty() && sensitiveHintKeywords.any { hintLower.contains(it) }) {
            return true
        }
        return false
    }

    fun isAiAndClipboardAllowed(snapshot: EditorSnapshot?, allowedPackages: Set<String>): Boolean {
        if (isSensitive(snapshot)) return false
        val pkg = snapshot?.packageName ?: return false
        return pkg in allowedPackages
    }
}
