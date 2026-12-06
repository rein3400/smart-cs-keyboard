package id.osee.smartcsime.ime

/**
 * Smart sentence-start auto-capitalization that never breaks /slash commands or URLs.
 */
object AutoCapHelper {
    private val sentenceEndRegex = Regex("""[.!?]\s+$""")

    fun shouldAutoCapitalize(textBeforeCursor: String): Boolean {
        if (textBeforeCursor.isEmpty()) return true
        if (textBeforeCursor.endsWith("\n")) return true
        val lastToken = textBeforeCursor.substringAfterLast(' ').substringAfterLast('\n')
        if (lastToken.startsWith("/") || lastToken.startsWith("http://") || lastToken.startsWith("https://")) {
            return false
        }
        return sentenceEndRegex.containsMatchIn(textBeforeCursor)
    }
}
