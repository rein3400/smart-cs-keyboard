package id.osee.smartcsime.ime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardTriggerTest {
    private val allowed = setOf("com.whatsapp", "one.anychat.app")

    @Test
    fun triggersOnlyOncePerFreshPlainTextClipInAllowedChatApp() {
        val gate = ClipboardTriggerGate(freshWindowMs = 30_000L)
        val waEditor = EditorSnapshot(inputType = 1, imeOptions = 0, packageName = "com.whatsapp")
        val now = 1_700_000_000_000L

        // Fresh plain-text clip -> MUST trigger
        assertTrue(gate.shouldReadClipboard(waEditor, allowed, hasPlainText = true, clipTimestampMs = now - 2_000L, nowMs = now))
        gate.markConsumed(now - 2_000L)

        // Same timestamp again -> MUST NOT re-read (avoids Android 12+ paste toast spam!)
        assertFalse(gate.shouldReadClipboard(waEditor, allowed, hasPlainText = true, clipTimestampMs = now - 2_000L, nowMs = now + 500L))

        // Stale clipboard (> 30s old) -> MUST NOT auto-read
        assertFalse(gate.shouldReadClipboard(waEditor, allowed, hasPlainText = true, clipTimestampMs = now - 45_000L, nowMs = now))

        // Non-text MIME -> MUST NOT read
        assertFalse(gate.shouldReadClipboard(waEditor, allowed, hasPlainText = false, clipTimestampMs = now - 1_000L, nowMs = now))

        // Sensitive password field -> MUST NEVER read even with fresh clip
        val pwEditor = EditorSnapshot(inputType = 0x00000081, imeOptions = 0, packageName = "com.whatsapp")
        assertFalse(gate.shouldReadClipboard(pwEditor, allowed, hasPlainText = true, clipTimestampMs = now - 500L, nowMs = now))
    }
}
