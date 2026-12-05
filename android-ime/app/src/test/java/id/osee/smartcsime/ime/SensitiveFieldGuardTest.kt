package id.osee.smartcsime.ime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveFieldGuardTest {
    private val allowedApps = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "one.anychat.app",
        "com.instagram.android",
        "org.telegram.messenger",
    )

    @Test
    fun blocksAllPasswordAndPinInputTypes() {
        // TYPE_CLASS_TEXT (1) | TYPE_TEXT_VARIATION_PASSWORD (0x80) = 129
        assertTrue(SensitiveFieldGuard.isSensitive(EditorSnapshot(inputType = 0x00000081, imeOptions = 0, packageName = "com.whatsapp")))
        // TYPE_CLASS_TEXT (1) | TYPE_TEXT_VARIATION_VISIBLE_PASSWORD (0x90) = 145
        assertTrue(SensitiveFieldGuard.isSensitive(EditorSnapshot(inputType = 0x00000091, imeOptions = 0, packageName = "com.whatsapp")))
        // TYPE_CLASS_TEXT (1) | TYPE_TEXT_VARIATION_WEB_PASSWORD (0xe0) = 225
        assertTrue(SensitiveFieldGuard.isSensitive(EditorSnapshot(inputType = 0x000000e1, imeOptions = 0, packageName = "com.whatsapp")))
        // TYPE_CLASS_NUMBER (2) | TYPE_NUMBER_VARIATION_PASSWORD (0x10) = 18
        assertTrue(SensitiveFieldGuard.isSensitive(EditorSnapshot(inputType = 0x00000012, imeOptions = 0, packageName = "com.whatsapp")))
    }

    @Test
    fun blocksNoPersonalizedLearningAndOtpHints() {
        // IME_FLAG_NO_PERSONALIZED_LEARNING = 0x01000000
        assertTrue(SensitiveFieldGuard.isSensitive(EditorSnapshot(inputType = 1, imeOptions = 0x01000000, packageName = "com.whatsapp")))
        assertTrue(SensitiveFieldGuard.isSensitive(EditorSnapshot(inputType = 1, imeOptions = 0, packageName = "com.whatsapp", hintText = "Masukkan kode OTP")))
        assertTrue(SensitiveFieldGuard.isSensitive(EditorSnapshot(inputType = 1, imeOptions = 0, packageName = "com.whatsapp", hintText = "Kata sandi akun")))
        assertTrue(SensitiveFieldGuard.isSensitive(EditorSnapshot(inputType = 1, imeOptions = 0, packageName = "com.whatsapp", hintText = "PIN m-Banking")))
    }

    @Test
    fun enforcesChatAppWhitelistForClipboardAndAi() {
        val whatsappChat = EditorSnapshot(inputType = 1, imeOptions = 0, packageName = "com.whatsapp", hintText = "Ketik pesan")
        val anychat = EditorSnapshot(inputType = 1, imeOptions = 0, packageName = "one.anychat.app", hintText = "Reply")
        val bcaBanking = EditorSnapshot(inputType = 1, imeOptions = 0, packageName = "com.bca", hintText = "Nominal")
        val chromeBrowser = EditorSnapshot(inputType = 1, imeOptions = 0, packageName = "com.android.chrome", hintText = "Search")

        assertTrue(SensitiveFieldGuard.isAiAndClipboardAllowed(whatsappChat, allowedApps))
        assertTrue(SensitiveFieldGuard.isAiAndClipboardAllowed(anychat, allowedApps))
        assertFalse(SensitiveFieldGuard.isAiAndClipboardAllowed(bcaBanking, allowedApps))
        assertFalse(SensitiveFieldGuard.isAiAndClipboardAllowed(chromeBrowser, allowedApps))
    }
}
