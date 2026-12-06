package id.osee.smartcsime.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import id.osee.smartcsime.data.ApiClient
import id.osee.smartcsime.data.AuthPrefs
import id.osee.smartcsime.data.LocalFaqStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Executive Light Material Onboarding Activity matching the OSEE Admin Console:
 * - Real-time 4-Step Readiness Checklist (Login, Sync, IME Enabled, Mic Permission)
 * - 1-Tap Server Connection Test (/healthz)
 * - Clean bordered cards with single OSEE Deep Teal (#0F766E) brand accent
 * - Built-in "Kotak Tes Keyboard OSEE" sandbox so CS can test /biaya-itp & VN immediately
 */
class OnboardingActivity : AppCompatActivity() {
    private object UI {
        const val BG = "#F8F9FA"
        const val CARD = "#FFFFFF"
        const val BORDER = "#E4E7EC"
        const val INPUT_BORDER = "#D0D5DD"
        const val INK = "#101828"
        const val MUTED = "#667085"
        const val TEAL = "#0F766E"
        const val TEAL_SOFT = "#F0FDFA"
        const val TEAL_BORDER = "#CCFBF1"
        const val GREEN_BG = "#ECFDF5"
        const val GREEN_TEXT = "#047857"
        const val AMBER_BG = "#FFFBEB"
        const val AMBER_TEXT = "#B45309"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: AuthPrefs
    private lateinit var faqStore: LocalFaqStore
    private lateinit var api: ApiClient

    private lateinit var checklistRow: LinearLayout
    private lateinit var statusTv: TextView
    private lateinit var micBadgeTv: TextView
    private lateinit var imeBadgeTv: TextView

    private val requestMicPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshReadinessUI()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AuthPrefs(this)
        faqStore = LocalFaqStore(this)
        api = ApiClient(prefs) { faqStore.wipeAll() }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor(UI.BG))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(36))
        }

        // Top Brand Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        header.addView(TextView(this).apply {
            text = "CS"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            background = solidRounded(UI.TEAL, 14f)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply { rightMargin = dp(12) }
        })
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(this).apply {
            text = "OSEE Smart CS Keyboard"
            setTextColor(Color.parseColor(UI.INK))
            textSize = 19f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        titleCol.addView(TextView(this).apply {
            text = "AI FAQ Recall • Voice Note Persona • v1.1.0"
            setTextColor(Color.parseColor(UI.MUTED))
            textSize = 12f
        })
        header.addView(titleCol)
        root.addView(header)

        // 4-Step Readiness Progress Strip
        checklistRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
        }
        root.addView(checklistRow)

        // Live Status Card
        statusTv = TextView(this).apply {
            setTextColor(Color.parseColor(UI.INK))
            textSize = 12.5f
            background = outlinedCard(UI.TEAL_SOFT, UI.TEAL_BORDER, 12f)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(16) }
        }
        root.addView(statusTv)

        // Card 1: Koneksi Server & Login
        val card1 = makeSectionCard("1. Koneksi Server & Login CS", "Masukkan URL backend OSEE dan akun agen kamu.")
        val urlInput = makeInput("URL Server (https://cs-api.osee.co.id)", prefs.baseUrl, InputType.TYPE_TEXT_VARIATION_URI)
        val emailInput = makeInput("Email CS (cs1@osee.co.id)", prefs.userEmail, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val passInput = makeInput("Password", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        card1.addView(urlInput)
        card1.addView(emailInput)
        card1.addView(passInput)

        card1.addView(makePrimaryButton("Login & Sync FAQ OSEE") {
            val url = urlInput.text.toString().trim()
            val email = emailInput.text.toString().trim()
            val pass = passInput.text.toString()
            if (url.isBlank() || email.isBlank() || pass.isBlank()) {
                statusTv.text = "Lengkapi URL Server, Email, dan Password dulu."
                return@makePrimaryButton
            }
            prefs.baseUrl = url
            statusTv.text = "Menghubungkan ke server..."
            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        val login = api.login(email, pass)
                        val sync = api.syncBootstrap(0L)
                        faqStore.wipeAll()
                        faqStore.applyDelta(sync.faqs)
                        Pair(login, sync)
                    }
                }
                res.onSuccess { (login, sync) ->
                    statusTv.text = "Berhasil masuk sebagai ${login.user.fullName}.\n" +
                        "Tersinkronisasi ${faqStore.countActive()} FAQ offline (v${sync.serverVersion}) & ${sync.personas.size} persona suara."
                    refreshReadinessUI()
                }.onFailure { err ->
                    statusTv.text = "Gagal login/sync: ${err.message}"
                }
            }
        })

        val subActions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        subActions.addView(makeSecondaryButton("Tes Server") {
            val url = urlInput.text.toString().trim()
            if (url.isBlank()) return@makeSecondaryButton
            prefs.baseUrl = url
            statusTv.text = "Mengecek /healthz..."
            scope.launch {
                val res = withContext(Dispatchers.IO) { runCatching { api.healthCheck() } }
                res.onSuccess { statusTv.text = it }
                    .onFailure { statusTv.text = "Server tidak terjangkau: ${it.message}" }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(6) }
        })
        subActions.addView(makeSecondaryButton("Sync FAQ") {
            if (!prefs.isLoggedIn()) {
                statusTv.text = "Login dulu sebelum sync FAQ."
                return@makeSecondaryButton
            }
            statusTv.text = "Sinkronisasi delta FAQ..."
            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        val sync = api.syncBootstrap(prefs.syncVersion)
                        faqStore.applyDelta(sync.faqs)
                        sync
                    }
                }
                res.onSuccess { sync ->
                    statusTv.text = "Sync sukses: ${faqStore.countActive()} FAQ lokal (server v${sync.serverVersion})."
                    refreshReadinessUI()
                }.onFailure { err ->
                    statusTv.text = "Gagal sync: ${err.message}"
                }
            }
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { leftMargin = dp(6) }
        })
        card1.addView(subActions)
        root.addView(card1)

        // Card 2: Aktivasi Keyboard & Izin Mikrofon
        val card2 = makeSectionCard("2. Aktivasi Keyboard & Izin Mic", "Diperlukan sekali agar keyboard & rekam Voice Note aktif di Android 14/15.")
        imeBadgeTv = makeStatusBadge()
        card2.addView(imeBadgeTv)
        val imeBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(12))
        }
        imeBtnRow.addView(makeSecondaryButton("Buka Pengaturan") {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(6) } })
        imeBtnRow.addView(makePrimaryButton("Pilih Keyboard") {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { leftMargin = dp(6) } })
        card2.addView(imeBtnRow)

        micBadgeTv = makeStatusBadge()
        card2.addView(micBadgeTv)
        card2.addView(makeSecondaryButton("Izinkan Mikrofon (Voice Note)") {
            requestMicPerm.launch(Manifest.permission.RECORD_AUDIO)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42)).apply { topMargin = dp(8) }
        })
        root.addView(card2)

        // Card 3: Built-In Live Keyboard Sandbox
        val card3 = makeSectionCard("3. Uji Coba Keyboard Langsung", "Tap kolom di bawah lalu ketik /biaya atau coba tombol Nada, Emoji, & Voice Note.")
        val sandboxInput = makeInput("Ketik /biaya-itp di sini untuk tes langsung...", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply {
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
        }
        card3.addView(sandboxInput)
        root.addView(card3)

        // Card 4: Privacy Summary
        val card4 = makeSectionCard("Proteksi Privasi Otomatis", null)
        card4.addView(TextView(this).apply {
            text = "• AI & clipboard mati total pada kolom Password, PIN, OTP, dan aplikasi Mobile Banking.\n" +
                "• Clipboard hanya dibaca pada WhatsApp, WA Business, AnyChat, IG, Telegram, & Messenger.\n" +
                "• Tekan 🌐 di pojok kanan keyboard untuk kembali ke Gboard dalam 1 ketukan."
            setTextColor(Color.parseColor(UI.MUTED))
            textSize = 12f
            setLineSpacing(dp(3).toFloat(), 1f)
        })
        root.addView(card4)

        scroll.addView(root)
        setContentView(scroll)
        refreshReadinessUI()
    }

    override fun onResume() {
        super.onResume()
        refreshReadinessUI()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun isImeEnabled(): Boolean {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        return imm.enabledInputMethodList.any { it.packageName == packageName }
    }

    private fun isMicGranted(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    }

    private fun refreshReadinessUI() {
        val loggedIn = prefs.isLoggedIn()
        val synced = faqStore.countActive() > 0
        val imeOn = isImeEnabled()
        val micOn = isMicGranted()

        checklistRow.removeAllViews()
        val steps = listOf(
            "Login" to loggedIn,
            "Sync" to synced,
            "IME" to imeOn,
            "Mic" to micOn,
        )
        for ((label, done) in steps) {
            checklistRow.addView(TextView(this).apply {
                text = if (done) "✓ $label" else "• $label"
                setTextColor(Color.parseColor(if (done) UI.GREEN_TEXT else UI.MUTED))
                textSize = 11.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                background = outlinedCard(if (done) UI.GREEN_BG else UI.CARD, if (done) "#A7F3D0" else UI.BORDER, 16f)
                setPadding(dp(6), dp(6), dp(6), dp(6))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(2)
                    rightMargin = dp(2)
                }
            })
        }

        statusTv.text = if (loggedIn) {
            "Aktif: ${prefs.userName} (${prefs.userEmail})  •  ${faqStore.countActive()} FAQ offline (v${prefs.syncVersion})"
        } else {
            "Belum login. Lengkapi Langkah 1 di bawah untuk menyinkronkan FAQ OSEE."
        }

        imeBadgeTv.text = if (imeOn) "✓ Keyboard OSEE sudah aktif di Pengaturan Android" else "● Keyboard OSEE belum diaktifkan di Pengaturan Android"
        imeBadgeTv.setTextColor(Color.parseColor(if (imeOn) UI.GREEN_TEXT else UI.AMBER_TEXT))
        imeBadgeTv.background = outlinedCard(if (imeOn) UI.GREEN_BG else UI.AMBER_BG, if (imeOn) "#A7F3D0" else "#FDE68A", 10f)

        micBadgeTv.text = if (micOn) "✓ Izin Mikrofon aktif (Voice Note siap)" else "● Izin Mikrofon belum aktif (diperlukan untuk rekam VN)"
        micBadgeTv.setTextColor(Color.parseColor(if (micOn) UI.GREEN_TEXT else UI.AMBER_TEXT))
        micBadgeTv.background = outlinedCard(if (micOn) UI.GREEN_BG else UI.AMBER_BG, if (micOn) "#A7F3D0" else "#FDE68A", 10f)
    }

    private fun makeSectionCard(title: String, subtitle: String?): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = outlinedCard(UI.CARD, UI.BORDER, 16f)
            setPadding(dp(16), dp(16), dp(16), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(14) }
            addView(TextView(context).apply {
                text = title
                setTextColor(Color.parseColor(UI.INK))
                textSize = 14.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            })
            if (!subtitle.isNullOrBlank()) {
                addView(TextView(context).apply {
                    text = subtitle
                    setTextColor(Color.parseColor(UI.MUTED))
                    textSize = 12f
                    setPadding(0, dp(3), 0, dp(12))
                })
            } else {
                addView(View(context).apply { layoutParams = LinearLayout.LayoutParams(1, dp(8)) })
            }
        }
    }

    private fun makeStatusBadge(): TextView = TextView(this).apply {
        textSize = 12f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(10), dp(8), dp(10), dp(8))
    }

    private fun makeInput(hint: String, initial: String, inputType: Int): EditText = EditText(this).apply {
        this.hint = hint
        setText(initial)
        setTextColor(Color.parseColor(UI.INK))
        setHintTextColor(Color.parseColor("#98A2B3"))
        textSize = 13.5f
        setInputType(inputType)
        background = outlinedCard(UI.CARD, UI.INPUT_BORDER, 10f)
        setPadding(dp(12), dp(11), dp(12), dp(11))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }
    }

    private fun makePrimaryButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.WHITE)
        textSize = 13.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        background = solidRounded(UI.TEAL, 12f)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(45)).apply {
            bottomMargin = dp(10)
        }
        setOnClickListener { onClick() }
    }

    private fun makeSecondaryButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor(UI.INK))
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        background = outlinedCard(UI.CARD, UI.INPUT_BORDER, 12f)
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(42))
        setOnClickListener { onClick() }
    }

    private fun outlinedCard(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }

    private fun solidRounded(fillHex: String, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setColor(Color.parseColor(fillHex))
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
