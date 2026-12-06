package id.osee.smartcsime.ime

/**
 * Splits multi-sentence FAQ answers into 1-3 short, natural WhatsApp bubbles.
 */
object BubbleSplitter {
    private val sentenceSplitRegex = Regex("""(?<=[.!?])\s+""")

    fun split(text: String, maxBubbles: Int = 3): List<String> {
        val clean = text.trim().replace(Regex("""\s+"""), " ")
        if (clean.isEmpty()) return emptyList()
        val sentences = sentenceSplitRegex.split(clean).map { it.trim() }.filter { it.isNotEmpty() }
        if (sentences.size <= 1) {
            if (clean.length > 110 && clean.contains(",")) {
                val idx = clean.indexOf(",")
                return listOf(clean.substring(0, idx + 1).trim(), clean.substring(idx + 1).trim())
                    .filter { it.isNotEmpty() }
            }
            return listOf(clean)
        }
        if (sentences.size <= maxBubbles) return sentences
        return listOf(
            sentences.first(),
            sentences.subList(1, sentences.size - 1).joinToString(" "),
            sentences.last(),
        )
    }
}
