package id.osee.smartcsime.ime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BubbleSplitterAndAutoCapTest {

    @Test
    fun splitsLongIndonesianAnswerInto2To3ShortWhatsAppBubbles() {
        val text = "Halo Kak, biaya tes TOEFL ITP Online Official Rp 650.000. " +
            "Sudah termasuk e-certificate resmi ETS. " +
            "Kakak rencananya mau ikut di hari apa?"
        val bubbles = BubbleSplitter.split(text, maxBubbles = 3)
        assertEquals(3, bubbles.size)
        assertTrue(bubbles[0].contains("650.000"))
        assertTrue(bubbles[1].contains("e-certificate"))
        assertTrue(bubbles[2].contains("hari apa"))
    }

    @Test
    fun keepsShortSingleSentenceIntact() {
        val shortMsg = "Sertifikat berlaku 2 tahun ya Kak."
        val bubbles = BubbleSplitter.split(shortMsg, maxBubbles = 3)
        assertEquals(1, bubbles.size)
        assertEquals(shortMsg, bubbles[0])
    }

    @Test
    fun autoCapitalizesAtSentenceBoundariesOnly() {
        assertTrue(AutoCapHelper.shouldAutoCapitalize(""))
        assertTrue(AutoCapHelper.shouldAutoCapitalize("Halo Kak. "))
        assertTrue(AutoCapHelper.shouldAutoCapitalize("Kapan jadwalnya? "))
        assertTrue(AutoCapHelper.shouldAutoCapitalize("Siap Kak!\n"))
        assertFalse(AutoCapHelper.shouldAutoCapitalize("Halo "))
        assertFalse(AutoCapHelper.shouldAutoCapitalize("/biaya"))
        assertFalse(AutoCapHelper.shouldAutoCapitalize("https://ibt."))
    }
}
