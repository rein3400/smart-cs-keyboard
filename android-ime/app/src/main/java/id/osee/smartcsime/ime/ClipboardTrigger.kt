package id.osee.smartcsime.ime

/**
 * Android 12+ paste-toast-safe clipboard trigger gate.
 * Inspects clip metadata timestamp BEFORE calling getPrimaryClip() so the IME never
 * spams system paste toasts or reads stale/banking clipboards.
 */
class ClipboardTriggerGate(
    private val freshWindowMs: Long = 30_000L,
) {
    private var lastConsumedTimestampMs: Long = -1L

    fun shouldReadClipboard(
        editor: EditorSnapshot?,
        allowedPackages: Set<String>,
        hasPlainText: Boolean,
        clipTimestampMs: Long,
        nowMs: Long,
    ): Boolean {
        if (!SensitiveFieldGuard.isAiAndClipboardAllowed(editor, allowedPackages)) return false
        if (!hasPlainText) return false
        if (clipTimestampMs <= 0L) return false
        if (clipTimestampMs == lastConsumedTimestampMs) return false
        val ageMs = nowMs - clipTimestampMs
        if (ageMs < -5_000L || ageMs > freshWindowMs) return false
        return true
    }

    fun markConsumed(clipTimestampMs: Long) {
        lastConsumedTimestampMs = clipTimestampMs
    }
}
