package id.osee.smartcsime.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatBubbleExtractorAndStoreTest {
    private val allowedApps = setOf(
        "com.whatsapp",
        "com.whatsapp.w4b",
        "one.anychat.app",
        "com.instagram.android",
        "org.telegram.messenger",
        "id.osee.smartcsime",
    )

    @Test
    fun extractsWhatsAppCustomerAndCsBubblesAndFiltersUiChrome() {
        val nodes = listOf(
            // Top header (must be ignored)
            ScreenNodeSnapshot("Budi Santoso", 160, 60, 600, 120),
            ScreenNodeSnapshot("online", 160, 125, 320, 165),
            // Date separator & encryption banner (must be ignored)
            ScreenNodeSnapshot("Hari ini", 440, 220, 640, 260),
            ScreenNodeSnapshot("Pesan dan panggilan terenkripsi secara end-to-end.", 100, 280, 980, 340),
            // Customer bubble on left
            ScreenNodeSnapshot("Halo min, biaya TOEFL ITP brp ya?", 42, 420, 760, 510),
            ScreenNodeSnapshot("14:30", 670, 512, 755, 545),
            // CS bubble on right
            ScreenNodeSnapshot("Halo Kak, biaya ITP Rp 650.000 sudah termasuk e-certificate.", 250, 600, 1035, 720),
            ScreenNodeSnapshot("14:31", 930, 722, 1020, 755),
            // Customer follow-up bubble on left
            ScreenNodeSnapshot("Jadwal terdekat hari apa aja kak?", 42, 820, 720, 905),
            ScreenNodeSnapshot("14:32", 630, 908, 715, 940),
            // Bottom composer input (editable, must be ignored)
            ScreenNodeSnapshot("Ketik pesan", 120, 2120, 820, 2220, isEditable = true),
        )

        val extracted = ChatBubbleExtractor.extractMessages(
            packageName = "com.whatsapp",
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            nodes = nodes,
            allowedPackages = allowedApps,
        )

        assertEquals(3, extracted.size)
        assertEquals("customer", extracted[0].role)
        assertEquals("Halo min, biaya TOEFL ITP brp ya?", extracted[0].text)
        assertEquals("cs", extracted[1].role)
        assertEquals("Halo Kak, biaya ITP Rp 650.000 sudah termasuk e-certificate.", extracted[1].text)
        assertEquals("customer", extracted[2].role)
        assertEquals("Jadwal terdekat hari apa aja kak?", extracted[2].text)
    }

    @Test
    fun blocksNonWhitelistedAppsPasswordNodesAndOtpSecrets() {
        val bankingNodes = listOf(
            ScreenNodeSnapshot("Saldo Anda Rp 25.000.000", 40, 500, 760, 580),
        )
        assertTrue(
            ChatBubbleExtractor.extractMessages(
                packageName = "com.bca",
                screenWidthPx = 1080,
                screenHeightPx = 2400,
                nodes = bankingNodes,
                allowedPackages = allowedApps,
            ).isEmpty()
        )

        val sensitiveWaNodes = listOf(
            ScreenNodeSnapshot("rahasia_password_123", 40, 420, 700, 500, isPassword = true),
            ScreenNodeSnapshot("Kode OTP kamu adalah 884921 jangan bagikan", 40, 540, 820, 620),
            ScreenNodeSnapshot("Nomor kartu 4532 1234 5678 9012 CVV 889", 40, 660, 820, 740),
            ScreenNodeSnapshot("Min jadwal tes sabtu masih ada?", 40, 780, 740, 860),
        )
        val extracted = ChatBubbleExtractor.extractMessages(
            packageName = "com.whatsapp",
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            nodes = sensitiveWaNodes,
            allowedPackages = allowedApps,
        )

        assertEquals(1, extracted.size)
        assertEquals("Min jadwal tes sabtu masih ada?", extracted[0].text)
        assertFalse(ChatContextGuard.containsSensitiveContent("Min jadwal tes sabtu masih ada?"))
        assertTrue(ChatContextGuard.containsSensitiveContent("Kode OTP saya 482910"))
    }

    @Test
    fun chatContextStoreTracksFreshnessPrefersActivePackageAndClearsOnRevoke() {
        ChatContextStore.clearAll()
        val now = 1_000_000L

        ChatContextStore.updateFromNotification(
            packageName = "com.whatsapp",
            senderName = "Siti",
            messageText = "Min cara daftar ITP gimana?",
            timestampMs = now,
        )
        val fromNotif = ChatContextStore.getFreshContext("com.whatsapp", nowMs = now + 5_000L)
        assertNotNull(fromNotif)
        assertEquals("notification", fromNotif!!.source)
        assertEquals("Min cara daftar ITP gimana?", fromNotif.latestCustomerMessage())

        // Accessibility screen read for same package supersedes notification snapshot
        ChatContextStore.updateFromScreen(
            packageName = "com.whatsapp",
            messages = listOf(
                ChatMessageItem("customer", "Min cara daftar ITP gimana?"),
                ChatMessageItem("cs", "Halo Kak, bisa lewat link pendaftaran kami."),
                ChatMessageItem("customer", "Bayarnya bisa QRIS gak?"),
            ),
            timestampMs = now + 10_000L,
        )
        val fromScreen = ChatContextStore.getFreshContext("com.whatsapp", nowMs = now + 15_000L)
        assertNotNull(fromScreen)
        assertEquals("accessibility", fromScreen!!.source)
        assertEquals("Bayarnya bisa QRIS gak?", fromScreen.latestCustomerMessage())
        assertEquals(3, fromScreen.messages.size)

        // Expired snapshot (> 5 min) returns null
        assertNull(ChatContextStore.getFreshContext("com.whatsapp", nowMs = now + 400_000L))

        // Wipe on revoke clears everything immediately
        ChatContextStore.clearAll()
        assertNull(ChatContextStore.getFreshContext("com.whatsapp", nowMs = now + 15_000L))
    }
}
