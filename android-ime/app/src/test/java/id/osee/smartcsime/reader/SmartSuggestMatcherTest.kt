package id.osee.smartcsime.reader

import id.osee.smartcsime.data.LocalFaq
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartSuggestMatcherTest {
    private val sampleFaqs = listOf(
        LocalFaq(
            id = "f1",
            shortcut = "/biaya-itp",
            category = "pembayaran",
            title = "Biaya TOEFL ITP Online Official",
            answerText = "Halo Kak, biaya tes TOEFL ITP Online Official Rp 650.000 sudah termasuk e-certificate ETS.",
            version = 1,
        ),
        LocalFaq(
            id = "f2",
            shortcut = "/jadwal-itp",
            category = "jadwal",
            title = "Jadwal Tes TOEFL ITP Terdekat",
            answerText = "Halo Kak, tes TOEFL ITP tersedia setiap Rabu, Sabtu, dan Minggu jam 09.00 dan 13.00 WIB.",
            version = 2,
        ),
    )

    @Test
    fun suggestsMatchingOfflineRepliesForCustomerChatWhenBackendUnavailable() {
        val offline = SmartSuggestMatcher.buildOfflineSuggestions(
            faqs = sampleFaqs,
            customerMessage = "min biaya toefl itp brp ya?",
        )
        assertEquals(3, offline.size)
        assertTrue(offline[0].text.contains("650.000"))
        assertEquals("f1", offline[0].faqId)
    }

    @Test
    fun predictsCsRepliesWhileTypingWithoutSlash() {
        val typingMatches = SmartSuggestMatcher.suggestWhileTyping(
            faqs = sampleFaqs,
            currentInput = "biaya itp",
        )
        assertTrue(typingMatches.isNotEmpty())
        assertTrue(typingMatches.first().text.contains("650.000"))

        val quickMatches = SmartSuggestMatcher.suggestWhileTyping(
            faqs = sampleFaqs,
            currentInput = "sebentar",
        )
        assertTrue(quickMatches.isNotEmpty())
        assertTrue(quickMatches.first().text.lowercase().contains("cek"))
    }
}
