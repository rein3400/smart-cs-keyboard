package id.osee.smartcsime.reader

/**
 * Immutable snapshot of an on-screen text node extracted from AccessibilityNodeInfo.
 * Pure Kotlin so chat-bubble classification can be thoroughly unit-tested on JVM.
 */
data class ScreenNodeSnapshot(
    val text: String,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val isPassword: Boolean = false,
    val isEditable: Boolean = false,
    val viewIdResourceName: String? = null,
)

data class ChatMessageItem(
    val role: String, // "customer" | "cs"
    val text: String,
)

/**
 * Extracts recent customer & CS chat bubbles from a whitelisted chat app screen.
 * Distinguishes incoming (left-aligned = customer) vs outgoing (right-aligned = cs)
 * using horizontal screen bounds while ignoring headers, composer boxes, timestamps, and secrets.
 */
object ChatBubbleExtractor {
    private val whitespaceRegex = Regex("""\s+""")

    fun extractMessages(
        packageName: String?,
        screenWidthPx: Int,
        screenHeightPx: Int,
        nodes: List<ScreenNodeSnapshot>,
        allowedPackages: Set<String>,
        maxMessages: Int = 6,
    ): List<ChatMessageItem> {
        if (!ChatContextGuard.isPackageAllowed(packageName, allowedPackages)) return emptyList()
        if (screenWidthPx <= 0 || screenHeightPx <= 0 || nodes.isEmpty()) return emptyList()

        val headerCutoffY = (screenHeightPx * 0.11f).toInt()
        val composerCutoffY = (screenHeightPx * 0.87f).toInt()

        val validNodes = nodes.asSequence()
            .filter { !it.isPassword && !it.isEditable }
            .filter { it.top >= headerCutoffY && it.bottom <= composerCutoffY }
            .filter { it.right > it.left && it.bottom > it.top }
            .mapNotNull { node ->
                val cleaned = whitespaceRegex.replace(node.text.trim(), " ")
                if (cleaned.length > 900) return@mapNotNull null
                if (ChatContextGuard.isUiNoise(cleaned)) return@mapNotNull null
                if (ChatContextGuard.containsSensitiveContent(cleaned)) return@mapNotNull null
                // Skip centered tiny system pill banners (e.g. "2 unread messages")
                val width = node.right - node.left
                val centerX = (node.left + node.right) / 2f
                val isCenteredNarrow =
                    width < screenWidthPx * 0.48f &&
                        centerX > screenWidthPx * 0.40f &&
                        centerX < screenWidthPx * 0.60f &&
                        cleaned.length < 28 &&
                        !cleaned.contains("?")
                if (isCenteredNarrow) return@mapNotNull null
                Pair(node, cleaned)
            }
            .sortedWith(compareBy<Pair<ScreenNodeSnapshot, String>> { it.first.top }.thenBy { it.first.left })
            .toList()

        val result = ArrayList<ChatMessageItem>()
        for ((node, cleaned) in validNodes) {
            val role = classifyRole(node, screenWidthPx)
            val prev = result.lastOrNull()
            if (prev != null && prev.role == role && prev.text.equals(cleaned, ignoreCase = true)) {
                continue
            }
            result.add(ChatMessageItem(role = role, text = cleaned))
        }

        return if (result.size > maxMessages) result.takeLast(maxMessages) else result
    }

    internal fun classifyRole(node: ScreenNodeSnapshot, screenWidthPx: Int): String {
        val leftFrac = node.left.toFloat() / screenWidthPx.toFloat()
        val rightFrac = node.right.toFloat() / screenWidthPx.toFloat()
        val centerFrac = (leftFrac + rightFrac) / 2f

        // Outgoing CS bubbles hug the right edge and stay away from the far-left edge
        val isOutgoing =
            (rightFrac >= 0.80f && leftFrac >= 0.14f) ||
                (centerFrac >= 0.57f && leftFrac >= 0.18f)
        return if (isOutgoing) "cs" else "customer"
    }
}
