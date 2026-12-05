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
import android.view.inputmethod.InputMethodManager
import android.widget.Button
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
 * Companion onboarding & settings activity:
 * 1) Configure Backend URL & CS Login (JWT)
 * 2) Sync Offline FAQ Database
 * 3) Enable IME in Android Settings & Switch Input Method
 * 4) Grant Android 14+ RECORD_AUDIO runtime permission (cannot be requested from IME service)
 */
class OnboardingActivity : AppCompatActivity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: AuthPrefs
    private lateinit var faqStore: LocalFaqStore
    private lateinit var api: ApiClient
    private lateinit var statusTv: TextView
    private lateinit var micStatusTv: TextView

    private val requestMicPerm = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updateMicStatus(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = AuthPrefs(this)
        faqStore = LocalFaqStore(this)
        api = ApiClient(prefs) { faqStore.wipeAll() }

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(32))
        }

        root.addView(TextView(this).apply {
            text = "OSEE Smart CS AI Keyboard"
            setTextColor(Color.WHITE)
            textSize = 22f
            setTypeface(null, Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Setup 4 langkah: Login CS → Sync FAQ Offline → Aktifkan Keyboard → Izin Mic Voice Note."
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 13f
            setPadding(0, dp(4), 0, dp(16))
        })

        statusTv = TextView(this).apply {
            setTextColor(Color.parseColor("#34D399"))
            textSize = 13f
            background = cardBg("#1E293B")
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        refreshStatus()
        root.addView(statusTv)

        // Step 1: Server URL + Login
        val urlInput = makeInput("Backend URL (contoh: https://cs-api.osee.co.id)", prefs.baseUrl, InputType.TYPE_TEXT_VARIATION_URI)
        val emailInput = makeInput("Email CS (mis. cs1@osee.co.id)", prefs.userEmail, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
        val passInput = makeInput("Password", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)

        root.addView(sectionHeader("1. Koneksi Server & Login Agen CS"))
        root.addView(urlInput)
        root.addView(emailInput)
        root.addView(passInput)

        root.addView(makeActionButton("Login & Sync FAQ OSEE", "#10B981", Color.parseColor("#020617")) {
            val url = urlInput.text.toString().trim()
            val email = emailInput.text.toString().trim()
            val pass = passInput.text.toString()
            if (url.isBlank() || email.isBlank() || pass.isBlank()) {
                statusTv.text = "Lengkapi URL Server, Email, dan Password dulu."
                return@makeActionButton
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
                    statusTv.text = "Login sukses: ${login.user.fullName} (${login.user.brandName})\n" +
                        "Tersinkronisasi: ${faqStore.countActive()} FAQ offline (v${sync.serverVersion}) & ${sync.personas.size} Persona Suara."
                }.onFailure { err ->
                    statusTv.text = "Gagal login/sync: ${err.message}"
                }
            }
        })

        // Step 2: Manual Force Sync
        root.addView(makeActionButton("Sync Ulang FAQ Sekarang", "#0284C7", Color.WHITE) {
            if (!prefs.isLoggedIn()) {
                statusTv.text = "Silakan login dulu di Langkah 1."
                return@makeActionButton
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
                    statusTv.text = "Sync sukses! Total FAQ lokal: ${faqStore.countActive()} (server v${sync.serverVersion})."
                }.onFailure { err ->
                    statusTv.text = "Gagal sync: ${err.message}"
                }
            }
        })

        // Step 3: Enable & Switch IME
        root.addView(sectionHeader("2. Aktifkan Keyboard di Android"))
        root.addView(makeActionButton("Buka Pengaturan Keyboard Android", "#334155", Color.WHITE) {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        })
        root.addView(makeActionButton("Pilih OSEE Smart CS sebagai Keyboard Aktif", "#6366F1", Color.WHITE) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        })

        // Step 4: Android 14+ Mic Permission
        root.addView(sectionHeader("3. Izin Mikrofon (Voice Note Persona)"))
        micStatusTv = TextView(this).apply {
            textSize = 13f
            setPadding(0, dp(4), 0, dp(8))
        }
        updateMicStatus(
            ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        )
        root.addView(micStatusTv)
        root.addView(makeActionButton("Izinkan Mikrofon untuk Voice Note", "#EC4899", Color.WHITE) {
            requestMicPerm.launch(Manifest.permission.RECORD_AUDIO)
        })

        // Security Info Box
        root.addView(sectionHeader("4. Proteksi Privasi & Password"))
        root.addView(TextView(this).apply {
            text = "• Otomatis menonaktifkan AI & clipboard pada semua kolom Password, PIN, OTP, dan aplikasi Mobile Banking.\n" +
                "• Clipboard hanya dibaca pada aplikasi chat whitelist: WhatsApp, WA Business, AnyChat, Instagram, Telegram, Messenger.\n" +
                "• Tombol Gboard selalu tersedia di pojok kanan toolbar untuk kembali ke keyboard bawaan dalam 1 ketukan."
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            background = cardBg("#1E293B")
            setPadding(dp(12), dp(12), dp(12), dp(12))
        })

        scroll.addView(root)
        setContentView(scroll)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refreshStatus() {
        statusTv.text = if (prefs.isLoggedIn()) {
            "Status: Login sebagai ${prefs.userName} (${prefs.userEmail})\n" +
                "FAQ Offline siap: ${faqStore.countActive()} item (v${prefs.syncVersion})"
        } else {
            "Status: Belum login. Masukkan URL backend & akun CS OSEE di bawah."
        }
    }

    private fun updateMicStatus(granted: Boolean) {
        micStatusTv.text = if (granted) {
            "Izin Mikrofon: AKTIF (siap rekam Voice Note STT -> CS Wanita)"
        } else {
            "Izin Mikrofon: BELUM AKTIF (wajib untuk fitur tahan-rekam Voice Note)"
        }
        micStatusTv.setTextColor(Color.parseColor(if (granted) "#34D399" else "#FBBF24"))
    }

    private fun sectionHeader(title: String): TextView = TextView(this).apply {
        text = title
        setTextColor(Color.parseColor("#E2E8F0"))
        textSize = 14f
        setTypeface(null, Typeface.BOLD)
        setPadding(0, dp(18), 0, dp(8))
    }

    private fun makeInput(hint: String, initial: String, inputType: Int): EditText = EditText(this).apply {
        this.hint = hint
        setText(initial)
        setTextColor(Color.WHITE)
        setHintTextColor(Color.parseColor("#64748B"))
        setInputType(inputType)
        background = cardBg("#1E293B")
        setPadding(dp(12), dp(12), dp(12), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8) }
    }

    private fun makeActionButton(label: String, bgHex: String, textColor: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setTextColor(textColor)
            isAllCaps = false
            background = cardBg(bgHex)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(46),
            ).apply { bottomMargin = dp(8) }
            setOnClickListener { onClick() }
        }

    private fun cardBg(hex: String): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(10).toFloat()
        setColor(Color.parseColor(hex))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
