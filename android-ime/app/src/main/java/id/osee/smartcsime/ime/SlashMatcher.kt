package id.osee.smartcsime.ime

import id.osee.smartcsime.data.LocalFaq

/**
 * Pure-Kotlin <10ms offline slash command matcher and dynamic variable resolver.
 */
object SlashMatcher {
    private val trailingSlashRegex = Regex("""(?:^|\s)(/[a-zA-Z0-9_-]{1,40})$""")

    fun extractTrailingSlashToken(textBeforeCursor: String): String? {
        val match = trailingSlashRegex.find(textBeforeCursor) ?: return null
        return match.groupValues[1].lowercase()
    }

    fun searchOffline(faqs: List<LocalFaq>, rawQuery: String, limit: Int = 5): List<LocalFaq> {
        val q = rawQuery.trim().lowercase()
        val active = faqs.filter { !it.isDeleted }
        if (q.isEmpty() || q == "/") {
            return active.sortedBy { it.shortcut }.take(limit)
        }
        val queryWithoutSlash = q.removePrefix("/")
        val scored = active.mapNotNull { faq ->
            val sc = faq.shortcut.lowercase()
            val title = faq.title.lowercase()
            val body = faq.answerText.lowercase()
            val cat = faq.category.lowercase()
            val rank = when {
                sc == q || sc == "/$queryWithoutSlash" -> 0
                sc.startsWith(q) || sc.startsWith("/$queryWithoutSlash") -> 1
                sc.contains(queryWithoutSlash) -> 2
                title.contains(queryWithoutSlash) -> 3
                cat.contains(queryWithoutSlash) -> 4
                body.contains(queryWithoutSlash) -> 5
                else -> -1
            }
            if (rank >= 0) Pair(rank, faq) else null
        }
        return scored
            .sortedWith(compareBy<Pair<Int, LocalFaq>> { it.first }.thenBy { it.second.shortcut })
            .take(limit)
            .map { it.second }
    }

    fun resolveVariables(template: String, csName: String, hourOfDay: Int): String {
        val greeting = when (hourOfDay) {
            in 4..10 -> "Kak (selamat pagi)"
            in 11..14 -> "Kak (selamat siang)"
            in 15..17 -> "Kak (selamat sore)"
            else -> "Kak (selamat malam)"
        }
        return template
            .replace("{{sapaan_waktu}}", greeting)
            .replace("{{nama_cs}}", csName.ifBlank { "Tim CS OSEE" })
    }
}
