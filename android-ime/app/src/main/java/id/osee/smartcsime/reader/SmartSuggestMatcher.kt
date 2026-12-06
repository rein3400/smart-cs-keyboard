package id.osee.smartcsime.reader

import id.osee.smartcsime.data.LocalFaq

data class OfflineSuggestion(
    val style: String, // "utama" | "singkat" | "follow_up" | "cepat"
    val label: String,
    val text: String,
    val faqId: String? = null,
)

/**
 * Pure-Kotlin <5ms offline suggestion engine:
 * 1) Fallback 3-option replies when backend is unreachable or offline
 * 2) Live predictive CS reply chips while typing normal words (no "/" needed)
 */
object SmartSuggestMatcher {
    private val slangMap = mapOf(
        "brp" to "berapa",
        "hrg" to "harga",
        "jdwl" to "jadwal",
        "dftr" to "daftar",
        "byr" to "bayar",
        "tf" to "transfer",
        "trf" to "transfer",
        "gmn" to "gimana",
        "kpn" to "kapan",
        "bsk" to "besok",
        "tgl" to "tanggal",
        "sertif" to "sertifikat",
        "syrt" to "syarat",
        "rek" to "rekening",
    )

    private val stopWords = setOf(
        "kak", "kakak", "min", "admin", "ya", "yaa", "dong", "nih", "sih",
        "yang", "yg", "di", "ke", "ini", "itu", "mau", "ingin", "apa", "aja",
    )

    private val csQuickPhrases = listOf(
        Triple(listOf("halo", "hai", "pagi", "siang", "sore", "malam"), "⚡ Sapaan", "Halo Kak, ada yang bisa aku bantu hari ini? 😊"),
        Triple(listOf("sebentar", "cek", "tunggu", "bentar"), "⚡ Cek Dulu", "Sebentar ya Kak, aku bantu cek dulu datanya 🙏"),
        Triple(listOf("bukti", "transfer", "tf", "bayar"), "⚡ Minta Bukti", "Boleh kirimkan screenshot bukti transfer + nama lengkap pendaftarannya ya Kak? 🙏"),
        Triple(listOf("terima", "makasih", "sama"), "⚡ Penutup", "Sama-sama Kak 😊 Jika ada yang ingin ditanyakan lagi, langsung chat di sini ya!"),
        Triple(listOf("maaf", "kendala", "komplain", "error"), "⚡ Empati", "Mohon maaf atas ketidaknyamanannya ya Kak 🙏 Boleh kirim detail kendalanya biar langsung kami bantu cek?"),
        Triple(listOf("siap", "ditunggu", "oke"), "⚡ Konfirmasi", "Siap Kak, ditunggu ya! Nanti kabari aja kalau sudah siap ✅"),
        Triple(listOf("link", "daftar", "form"), "⚡ Bantu Daftar", "Kalau Kakak mau langsung daftar, boleh infokan jenis tes & rencana jadwalnya ya biar aku kirim panduannya 😊"),
    )

    private val tokenSplitRegex = Regex("""[^a-z0-9]+""")

    private fun tokenize(raw: String): List<String> {
        return tokenSplitRegex.split(raw.lowercase())
            .filter { it.length >= 2 }
            .map { slangMap[it] ?: it }
            .filter { it !in stopWords }
            .distinct()
    }

    private fun scoreFaq(faq: LocalFaq, queryTokens: List<String>, rawLower: String): Int {
        if (faq.isDeleted || queryTokens.isEmpty()) return 0
        val shortcut = faq.shortcut.lowercase()
        val title = faq.title.lowercase()
        val cat = faq.category.lowercase()
        val body = faq.answerText.lowercase()
        var score = 0
        for (tok in queryTokens) {
            if (shortcut.contains(tok)) score += 6
            if (title.contains(tok)) score += 5
            if (cat.contains(tok)) score += 3
            if (body.contains(tok)) score += 2
        }
        if (rawLower.length >= 3 && (shortcut.contains(rawLower) || title.contains(rawLower))) {
            score += 4
        }
        return score
    }

    fun buildOfflineSuggestions(faqs: List<LocalFaq>, customerMessage: String): List<OfflineSuggestion> {
        val rawLower = customerMessage.trim().lowercase()
        val tokens = tokenize(rawLower)
        val ranked = faqs
            .filter { !it.isDeleted }
            .map { it to scoreFaq(it, tokens, rawLower) }
            .filter { it.second >= 4 }
            .sortedByDescending { it.second }

        val top = ranked.firstOrNull()?.first
        if (top != null) {
            val shortText = shortenSentence(top.answerText)
            val followUp = when (top.category.lowercase()) {
                "pembayaran" -> "Kalau mau langsung daftar, boleh infokan rencana tanggal tesnya ya Kak biar aku kirim panduan bayar VA/QRIS-nya."
                "jadwal" -> "Kakak paling nyaman ikut sesi pagi atau siang ya? Biar langsung aku bantu daftarkan."
                "pendaftaran" -> "Boleh infokan jenis tes yang dipilih ya Kak, biar langsung aku bantu proses pendaftarannya."
                else -> "Ada bagian lain yang masih ingin ditanyakan, atau mau sekalian dibantu daftar Kak?"
            }
            return listOf(
                OfflineSuggestion("utama", "✦ Utama (Offline)", top.answerText, top.id),
                OfflineSuggestion("singkat", "⚡ Singkat", shortText, top.id),
                OfflineSuggestion("follow_up", "👉 Follow-up", followUp, top.id),
            )
        }

        // Conversational offline fallback
        return listOf(
            OfflineSuggestion("utama", "✦ Utama (Offline)", "Halo Kak, boleh jelaskan sedikit detail kebutuhannya ya biar aku bantu arahkan info yang tepat 😊"),
            OfflineSuggestion("singkat", "⚡ Singkat", "Sebentar ya Kak, aku bantu cek infonya dulu 🙏"),
            OfflineSuggestion("follow_up", "👉 Follow-up", "Kakak sedang cari info TOEFL ITP, TOEFL iBT, atau Kursus Persiapan ya?"),
        )
    }

    fun suggestWhileTyping(faqs: List<LocalFaq>, currentInput: String, limit: Int = 3): List<OfflineSuggestion> {
        val trimmed = currentInput.trim().lowercase()
        if (trimmed.length < 3 || trimmed.startsWith("/")) return emptyList()

        val tokens = tokenize(trimmed)
        val results = ArrayList<OfflineSuggestion>()

        // 1) Local FAQ hits
        val faqHits = faqs
            .filter { !it.isDeleted }
            .map { it to scoreFaq(it, tokens, trimmed) }
            .filter { it.second >= 5 }
            .sortedByDescending { it.second }
            .take(limit)

        for ((faq, _) in faqHits) {
            results.add(OfflineSuggestion("utama", "✦ ${faq.title}", faq.answerText, faq.id))
        }

        // 2) Instant CS phrase matches
        for ((keywords, label, text) in csQuickPhrases) {
            if (results.size >= limit) break
            if (keywords.any { kw -> trimmed.contains(kw) || tokens.any { it.startsWith(kw.take(4)) } }) {
                results.add(OfflineSuggestion("cepat", label, text, null))
            }
        }

        return results.take(limit)
    }

    private fun shortenSentence(text: String): String {
        val clean = text.trim().replace(Regex("""\s+"""), " ")
        val dot = clean.indexOf('.')
        val first = if (dot in 20..165) clean.substring(0, dot + 1) else clean.take(165)
        return if (first == clean) "Info singkat Kak: $first" else first
    }
}
