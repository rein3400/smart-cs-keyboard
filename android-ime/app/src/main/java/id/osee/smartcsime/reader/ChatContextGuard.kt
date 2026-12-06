package id.osee.smartcsime.reader

/**
 * Security & noise guard for chat screen/notification reading:
 * - Hard package whitelist (never inspects banking, browser, or system apps)
 * - Strips/rejects OTP, PIN, password, CVV, and card-number messages
 * - Filters chat app chrome (timestamps, date dividers, encryption notices, typing indicators)
 */
object ChatContextGuard {
    private val sensitiveKeywordRegex = Regex(
        """\b(?:otp|pin|m-pin|mpin|password|passcode|kata\s+sandi|cvv|cvc|kode\s+verifikasi|kode\s+rahasia|verification\s+code)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val cardNumberRegex = Regex("""(?<!\d)(?:\d{4}[\s-]?){3}\d{4}(?!\d)""")
    private val timestampOnlyRegex = Regex(
        """^\s*\d{1,2}[:.]\d{2}(?:\s*(?:am|pm|wib|wita|wit))?\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val dateDividerRegex = Regex(
        """^\s*(?:hari\s+ini|kemarin|today|yesterday|\d{1,2}\s+(?:jan|feb|mar|apr|mei|may|jun|jul|agu|aug|sep|okt|oct|nov|des|dec)[a-z]*(?:\s+\d{4})?|\d{1,2}/\d{1,2}/\d{2,4})\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val uiChromeExact = setOf(
        "online",
        "typing...",
        "sedang mengetik...",
        "mengetik...",
        "ketik pesan",
        "type a message",
        "message",
        "pesan",
        "kirim",
        "send",
        "unread messages",
        "pesan belum dibaca",
        "pesan suara",
        "voice message",
        "foto",
        "photo",
        "video",
        "stiker",
        "sticker",
        "dokumen",
        "document",
        "hapus",
        "salin",
        "teruskan",
        "balas",
        "reply",
        "forwarded",
        "diteruskan",
        "edited",
        "diedit",
        "dibaca",
        "read",
    )
    private val uiChromeSubstrings = listOf(
        "end-to-end",
        "terenkripsi",
        "encrypted",
        "pesan dan panggilan",
        "messages and calls are",
        "last seen",
        "terakhir dilihat",
        "ketuk untuk info kontak",
        "tap here for contact info",
        "bisnis ini menggunakan layanan aman",
        "this business uses a secure service",
        "pesan belum dibaca",
        "unread message",
    )

    fun isPackageAllowed(packageName: String?, allowedPackages: Set<String>): Boolean {
        if (packageName.isNullOrBlank()) return false
        return packageName in allowedPackages
    }

    fun containsSensitiveContent(rawText: String): Boolean {
        val text = rawText.trim()
        if (text.isEmpty()) return false
        if (sensitiveKeywordRegex.containsMatchIn(text)) return true
        if (cardNumberRegex.containsMatchIn(text)) return true
        return false
    }

    fun isUiNoise(rawText: String): Boolean {
        val clean = rawText.replace(Regex("""\s+"""), " ").trim()
        if (clean.length < 2) return true
        // Ignore symbol/emoji/check-only strings without any letter or digit
        if (!clean.any { it.isLetterOrDigit() }) return true
        if (timestampOnlyRegex.matches(clean)) return true
        if (dateDividerRegex.matches(clean)) return true
        val lower = clean.lowercase()
        if (lower in uiChromeExact) return true
        if (uiChromeSubstrings.any { lower.contains(it) }) return true
        return false
    }
}
