package id.osee.smartcsime.reader

/**
 * RAM-only thread-safe holder for the latest observed customer chat context.
 * NEVER persists customer messages to disk/SQLite and is wiped immediately on revoke.
 */
data class ChatContextSnapshot(
    val packageName: String,
    val source: String, // "accessibility" | "notification" | "sandbox"
    val senderName: String?,
    val messages: List<ChatMessageItem>,
    val timestampMs: Long,
) {
    fun latestCustomerMessage(): String? =
        messages.lastOrNull { it.role == "customer" }?.text ?: messages.lastOrNull()?.text

    fun signature(): String =
        "$packageName|$source|" + messages.joinToString("||") { "${it.role}:${it.text}" }
}

object ChatContextStore {
    private const val DEFAULT_MAX_AGE_MS = 5 * 60_000L
    private val lock = Any()
    private val byPackage = LinkedHashMap<String, ChatContextSnapshot>()
    private var latestOverall: ChatContextSnapshot? = null

    @Volatile
    var onContextChanged: ((ChatContextSnapshot) -> Unit)? = null

    fun updateFromScreen(
        packageName: String,
        messages: List<ChatMessageItem>,
        senderName: String? = null,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        if (messages.isEmpty()) return
        val snap = ChatContextSnapshot(
            packageName = packageName,
            source = "accessibility",
            senderName = senderName,
            messages = messages.takeLast(6),
            timestampMs = timestampMs,
        )
        storeAndNotify(snap)
    }

    fun updateFromNotification(
        packageName: String,
        senderName: String?,
        messageText: String,
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        val clean = messageText.trim()
        if (clean.isEmpty() || ChatContextGuard.isUiNoise(clean) || ChatContextGuard.containsSensitiveContent(clean)) {
            return
        }
        val mergedMessages = synchronized(lock) {
            val prev = byPackage[packageName]
            val sameSender = prev != null &&
                prev.source == "notification" &&
                (timestampMs - prev.timestampMs) <= 120_000L &&
                prev.senderName == senderName
            if (sameSender) {
                val base = prev!!.messages.toMutableList()
                if (base.lastOrNull()?.text != clean) {
                    base.add(ChatMessageItem("customer", clean))
                }
                base.takeLast(6)
            } else {
                listOf(ChatMessageItem("customer", clean))
            }
        }
        val snap = ChatContextSnapshot(
            packageName = packageName,
            source = "notification",
            senderName = senderName,
            messages = mergedMessages,
            timestampMs = timestampMs,
        )
        storeAndNotify(snap)
    }

    fun updateFromSandbox(
        messages: List<ChatMessageItem>,
        senderName: String? = "Simulasi Peserta",
        timestampMs: Long = System.currentTimeMillis(),
    ) {
        if (messages.isEmpty()) return
        val snap = ChatContextSnapshot(
            packageName = "id.osee.smartcsime",
            source = "sandbox",
            senderName = senderName,
            messages = messages.takeLast(6),
            timestampMs = timestampMs,
        )
        storeAndNotify(snap)
    }

    fun getFreshContext(
        activePackage: String?,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    ): ChatContextSnapshot? = synchronized(lock) {
        if (!activePackage.isNullOrBlank()) {
            val exact = byPackage[activePackage]
            if (exact != null && (nowMs - exact.timestampMs) <= maxAgeMs) {
                return@synchronized exact
            }
        }
        val latest = latestOverall
        if (latest != null && (nowMs - latest.timestampMs) <= maxAgeMs) {
            if (activePackage.isNullOrBlank() || latest.packageName == activePackage) {
                return@synchronized latest
            }
        }
        null
    }

    fun clearAll() {
        synchronized(lock) {
            byPackage.clear()
            latestOverall = null
        }
    }

    private fun storeAndNotify(snap: ChatContextSnapshot) {
        val changed = synchronized(lock) {
            val prev = byPackage[snap.packageName]
            val sigChanged = prev?.signature() != snap.signature()
            byPackage[snap.packageName] = snap
            latestOverall = snap
            sigChanged
        }
        if (changed) {
            onContextChanged?.invoke(snap)
        }
    }
}
