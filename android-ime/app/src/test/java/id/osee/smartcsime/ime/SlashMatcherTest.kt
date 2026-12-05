package id.osee.smartcsime.ime

import id.osee.smartcsime.data.LocalFaq
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SlashMatcherTest {
    private val sampleFaqs = listOf(
        LocalFaq("1", "/biaya-itp", "pembayaran", "Biaya TOEFL ITP", "Halo {{sapaan_waktu}}, biaya ITP Rp 650.000 oleh {{nama_cs}}.", 1, false),
        LocalFaq("2", "/biaya-ibt", "pembayaran", "Biaya TOEFL iBT", "Simulasi iBT Rp 150.000.", 2, false),
        LocalFaq("3", "/jadwal-itp", "jadwal", "Jadwal TOEFL ITP", "Jadwal Rabu Sabtu Minggu.", 3, false),
        LocalFaq("4", "/biaya-lama", "pembayaran", "Biaya Lama", "Deprecated", 4, true),
    )

    @Test
    fun extractsActiveSlashTokenAtCursor() {
        assertEquals("/biaya", SlashMatcher.extractTrailingSlashToken("halo kak /biaya"))
        assertEquals("/jadwal-itp", SlashMatcher.extractTrailingSlashToken("/jadwal-itp"))
        assertEquals(null, SlashMatcher.extractTrailingSlashToken("harga 12/12 besok"))
        assertEquals(null, SlashMatcher.extractTrailingSlashToken("halo kak"))
    }

    @Test
    fun matchesOfflineSlashAndFiltersDeletedTombstones() {
        val matches = SlashMatcher.searchOffline(sampleFaqs, "/biaya", limit = 5)
        assertEquals(2, matches.size)
        assertTrue(matches.none { it.shortcut == "/biaya-lama" })
        assertEquals("/biaya-ibt", matches[0].shortcut)
        assertEquals("/biaya-itp", matches[1].shortcut)
    }

    @Test
    fun resolvesDynamicVariablesDeterministically() {
        val resolvedMorning = SlashMatcher.resolveVariables(
            template = "Halo {{sapaan_waktu}}, dibantu {{nama_cs}}.",
            csName = "Rina",
            hourOfDay = 9,
        )
        assertEquals("Halo Kak (selamat pagi), dibantu Rina.", resolvedMorning)

        val resolvedNight = SlashMatcher.resolveVariables(
            template = "{{sapaan_waktu}}!",
            csName = "Rina",
            hourOfDay = 20,
        )
        assertEquals("Kak (selamat malam)!", resolvedNight)
    }
}
