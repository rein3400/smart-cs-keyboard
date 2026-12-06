package id.osee.smartcsime.reader

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.graphics.Rect
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import id.osee.smartcsime.data.AuthPrefs

/**
 * Strictly-scoped AccessibilityService that reads visible customer/CS chat bubbles
 * ONLY inside whitelisted messaging apps (WhatsApp, WA Business, AnyChat, IG, Telegram, Messenger).
 * Never inspects banking, browsers, password fields, or editable input boxes, and keeps context in RAM only.
 */
class ChatScreenReaderService : AccessibilityService() {
    companion object {
        private const val MIN_SCAN_INTERVAL_MS = 350L
        private const val MAX_TRAVERSAL_DEPTH = 28
        private const val MAX_NODES = 240

        @Volatile
        private var activeInstance: ChatScreenReaderService? = null

        fun isEnabled(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            ).orEmpty()
            val target = ComponentName(context, ChatScreenReaderService::class.java)
            return enabled.split(':').any { entry ->
                entry.equals(target.flattenToString(), ignoreCase = true) ||
                    entry.equals(target.flattenToShortString(), ignoreCase = true)
            }
        }

        /** Forces an immediate live scan of the currently visible whitelisted chat window. */
        fun triggerLiveScan(expectedPackage: String? = null): Boolean {
            val svc = activeInstance ?: return false
            return svc.scanActiveWindow(expectedPackage = expectedPackage, force = true)
        }
    }

    private lateinit var prefs: AuthPrefs
    private var lastScanMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        prefs = AuthPrefs(this)
        activeInstance = this
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    override fun onInterrupt() {
        // Nothing to cancel; scans are synchronous, bounded, and non-blocking.
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (!::prefs.isInitialized) prefs = AuthPrefs(this)
        if (!ChatContextGuard.isPackageAllowed(pkg, prefs.getAllowedPackages())) return
        scanActiveWindow(expectedPackage = pkg, force = false)
    }

    internal fun scanActiveWindow(expectedPackage: String?, force: Boolean): Boolean {
        if (!::prefs.isInitialized) prefs = AuthPrefs(this)
        val now = System.currentTimeMillis()
        if (!force && (now - lastScanMs) < MIN_SCAN_INTERVAL_MS) return false

        val root = rootInActiveWindow ?: return false
        val pkg = root.packageName?.toString() ?: expectedPackage ?: return false
        val allowed = prefs.getAllowedPackages()
        if (!ChatContextGuard.isPackageAllowed(pkg, allowed)) return false

        lastScanMs = now
        val dm = resources.displayMetrics
        val widthPx = dm.widthPixels
        val heightPx = dm.heightPixels

        val snapshots = ArrayList<ScreenNodeSnapshot>(64)
        var detectedSender: String? = null
        val rect = Rect()

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || depth > MAX_TRAVERSAL_DEPTH || snapshots.size >= MAX_NODES) return
            if (!node.isVisibleToUser) return
            if (node.isPassword) return

            val rawText = node.text?.toString()?.trim().orEmpty()
            if (rawText.isNotEmpty()) {
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0) {
                    // Try to capture contact/chat title from top app bar without treating it as a bubble
                    if (detectedSender == null && rect.top < (heightPx * 0.11f).toInt() && !node.isEditable) {
                        if (rawText.length in 2..48 && !ChatContextGuard.isUiNoise(rawText)) {
                            detectedSender = rawText
                        }
                    }
                    snapshots.add(
                        ScreenNodeSnapshot(
                            text = rawText,
                            left = rect.left,
                            top = rect.top,
                            right = rect.right,
                            bottom = rect.bottom,
                            isPassword = node.isPassword,
                            isEditable = node.isEditable,
                            viewIdResourceName = node.viewIdResourceName,
                        )
                    )
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                if (snapshots.size >= MAX_NODES) break
                walk(node.getChild(i), depth + 1)
            }
        }

        runCatching { walk(root, 0) }

        val messages = ChatBubbleExtractor.extractMessages(
            packageName = pkg,
            screenWidthPx = widthPx,
            screenHeightPx = heightPx,
            nodes = snapshots,
            allowedPackages = allowed,
            maxMessages = 6,
        )
        if (messages.isEmpty()) return false

        ChatContextStore.updateFromScreen(
            packageName = pkg,
            messages = messages,
            senderName = detectedSender,
            timestampMs = now,
        )
        return true
    }
}
