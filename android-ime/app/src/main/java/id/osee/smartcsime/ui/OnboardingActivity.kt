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
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import id.osee.smartcsime.data.AiConfigPolicy
import id.osee.smartcsime.data.ApiClient
import id.osee.smartcsime.data.AuthPrefs
import id.osee.smartcsime.data.LocalFaqStore
import id.osee.smartcsime.data.OpenRouterModelItemDto
import id.osee.smartcsime.reader.ChatContextStore
import id.osee.smartcsime.reader.ChatMessageItem
import id.osee.smartcsime.reader.ChatNotificationListenerService
import id.osee.smartcsime.reader.ChatScreenReaderService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
    private lateinit var autoReadBadgeTv: TextView
    private lateinit var aiConfigCard: LinearLayout
    private lateinit var aiConfigBadgeTv: TextView
    private lateinit var aiProviderRow: LinearLayout
    private lateinit var aiModelInput: EditText
    private lateinit var aiKeyInput: EditText
    private lateinit var aiSaveBtn: TextView
    private var selectedAiProvider: String = "openrouter"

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
            text = "AI Chat Suggest • FAQ Recall • Voice Note • v1.2.0"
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
                    loadAdminAiConfigIfAuthorized()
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

        // Card 2B: Auto-Baca Chat Customer untuk AI Suggests (Zero Copy-Paste)
        val cardAutoRead = makeSectionCard(
            "3. Auto-Baca Chat Customer (AI Suggests)",
            "Aktifkan agar AI langsung membaca pesan customer di WA/AnyChat/IG dan memunculkan 3 opsi balasan siap tap tanpa copy-paste.",
        )
        autoReadBadgeTv = makeStatusBadge()
        cardAutoRead.addView(autoReadBadgeTv)
        val autoReadRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, dp(8))
        }
        autoReadRow.addView(makePrimaryButton("Baca Layar Chat") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(6) } })
        autoReadRow.addView(makeSecondaryButton("Baca Notifikasi") {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }.apply { layoutParams = LinearLayout.LayoutParams(0, dp(42), 1f).apply { leftMargin = dp(6) } })
        cardAutoRead.addView(autoReadRow)
        cardAutoRead.addView(TextView(this).apply {
            text = "Tips Android 13+: jika tombol Aksesibilitas terkunci untuk APK internal, buka Info Aplikasi → ⋮ kanan atas → Izinkan pengaturan terbatas."
            setTextColor(Color.parseColor(UI.MUTED))
            textSize = 11.5f
            setLineSpacing(dp(2).toFloat(), 1f)
        })
        root.addView(cardAutoRead)

        // Card 4: Built-In Live AI Suggest & Keyboard Sandbox
        val card3 = makeSectionCard(
            "4. Simulasi AI Suggest Langsung",
            "Pilih pesan customer di bawah, lalu tap kolom balas — keyboard akan otomatis menampilkan 3 saran balasan AI.",
        )
        val simPreviewTv = TextView(this).apply {
            text = "Chat customer aktif: \"Min biaya TOEFL ITP brp ya?\""
            setTextColor(Color.parseColor(UI.TEAL))
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = outlinedCard(UI.TEAL_SOFT, UI.TEAL_BORDER, 10f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        val sandboxInput = makeInput("Tap di sini — 3 AI Suggest langsung muncul di atas keyboard...", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply {
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
        }
        val sampleCustomerChats = listOf(
            "Biaya ITP" to "Min biaya TOEFL ITP brp ya?",
            "Jadwal Tes" to "Jadwal tes TOEFL ITP sabtu minggu masih ada?",
            "Sudah TF" to "Kak saya udah transfer ya barusan",
        )
        val sampleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        for ((chipLabel, chatMsg) in sampleCustomerChats) {
            sampleRow.addView(makeSecondaryButton(chipLabel) {
                simPreviewTv.text = "Chat customer aktif: \"$chatMsg\""
                ChatContextStore.updateFromSandbox(
                    messages = listOf(ChatMessageItem("customer", chatMsg)),
                    senderName = "Simulasi Peserta",
                )
                sandboxInput.setText("")
                sandboxInput.requestFocus()
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.showSoftInput(sandboxInput, InputMethodManager.SHOW_IMPLICIT)
            }.apply {
                textSize = 12f
                layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply {
                    leftMargin = dp(2)
                    rightMargin = dp(2)
                }
            })
        }
        // Pre-seed default sandbox customer message so tapping input immediately demonstrates AI Suggest
        ChatContextStore.updateFromSandbox(
            messages = listOf(ChatMessageItem("customer", sampleCustomerChats.first().second)),
            senderName = "Simulasi Peserta",
        )
        card3.addView(sampleRow)
        card3.addView(simPreviewTv)
        card3.addView(sandboxInput)
        root.addView(card3)

        // Card 5: Admin-Only OpenRouter / AI Provider Configuration UI
        aiConfigCard = makeSectionCard(
            "5. AI Provider (OpenRouter) — Admin",
            "Pilih sendiri model OpenRouter langsung dari katalog live, isi API key (terenkripsi di server), dan berlaku untuk seluruh tim CS.",
        ).apply { visibility = View.GONE }
        aiConfigBadgeTv = makeStatusBadge().apply {
            text = "Memuat konfigurasi AI server..."
            setTextColor(Color.parseColor(UI.MUTED))
            background = outlinedCard(UI.BG, UI.BORDER, 10f)
        }
        aiConfigCard.addView(aiConfigBadgeTv)

        val providerScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(10), 0, dp(10))
        }
        aiProviderRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        providerScroll.addView(aiProviderRow)
        aiConfigCard.addView(providerScroll)
        rebuildAiProviderChips()

        aiModelInput = makeInput("Pilih model dari katalog OpenRouter atau ketik slug...", "", InputType.TYPE_CLASS_TEXT).apply {
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    refreshAiSaveButtonState()
                }
            })
        }
        aiKeyInput = makeInput("OpenRouter API Key (sk-or-v1-... • kosongkan untuk simpan key lama)", "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        aiConfigCard.addView(aiModelInput)

        val pickModelBtn = makeSecondaryButton("🔍 Pilih Model OpenRouter (Katalog Live)") {
            openOpenRouterModelPickerDialog()
        }.apply {
            setTextColor(Color.parseColor(UI.TEAL))
            background = outlinedCard(UI.TEAL_SOFT, UI.TEAL_BORDER, 12f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(42),
            ).apply { bottomMargin = dp(10) }
        }
        aiConfigCard.addView(pickModelBtn)
        aiConfigCard.addView(aiKeyInput)

        aiSaveBtn = makePrimaryButton("Simpan AI Provider") {
            val model = aiModelInput.text.toString().trim()
            val errMsg = AiConfigPolicy.validationError(selectedAiProvider, model)
            if (errMsg != null) {
                aiConfigBadgeTv.text = errMsg
                aiConfigBadgeTv.setTextColor(Color.parseColor(UI.AMBER_TEXT))
                aiConfigBadgeTv.background = outlinedCard(UI.AMBER_BG, "#FDE68A", 10f)
                return@makePrimaryButton
            }
            val key = aiKeyInput.text.toString().trim().ifBlank { null }
            aiConfigBadgeTv.text = "Menyimpan pengaturan AI ($selectedAiProvider)..."
            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    runCatching { api.updateAiConfig(selectedAiProvider, model, apiKey = key) }
                }
                res.onSuccess { dto ->
                    aiKeyInput.setText("")
                    applyAiConfigBadge(dto.provider, dto.model, dto.hasApiKey, dto.apiKeyMasked)
                    refreshAiSaveButtonState()
                    val modelLabel = dto.model.ifBlank { "lokal" }
                    statusTv.text = "AI Provider tersimpan: ${dto.provider.uppercase()} ($modelLabel)."
                }.onFailure { err ->
                    aiConfigBadgeTv.text = "Gagal simpan AI Provider: ${err.message}"
                    aiConfigBadgeTv.setTextColor(Color.parseColor(UI.AMBER_TEXT))
                    aiConfigBadgeTv.background = outlinedCard(UI.AMBER_BG, "#FDE68A", 10f)
                }
            }
        }
        aiConfigCard.addView(aiSaveBtn)
        refreshAiSaveButtonState()
        root.addView(aiConfigCard)

        // Card 6: Privacy Summary
        val card4 = makeSectionCard("Proteksi Privasi Otomatis", null)
        card4.addView(TextView(this).apply {
            text = "• AI, auto-baca chat, & clipboard mati total pada kolom Password, PIN, OTP, dan aplikasi Mobile Banking.\n" +
                "• Auto-baca chat hanya aktif di WhatsApp, WA Business, AnyChat, IG, Telegram, & Messenger; chat hanya di RAM (Zero-PII).\n" +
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
        loadAdminAiConfigIfAuthorized()
    }

    private fun rebuildAiProviderChips() {
        if (!::aiProviderRow.isInitialized) return
        aiProviderRow.removeAllViews()
        val providers = listOf(
            "openrouter" to "OpenRouter",
            "gemini" to "Gemini",
            "groq" to "Groq",
            "openai" to "OpenAI",
            "deterministic" to "Offline",
        )
        for ((code, label) in providers) {
            val active = selectedAiProvider == code
            aiProviderRow.addView(TextView(this).apply {
                text = label
                setTextColor(Color.parseColor(if (active) "#FFFFFF" else UI.INK))
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                background = if (active) solidRounded(UI.TEAL, 16f) else outlinedCard(UI.CARD, UI.INPUT_BORDER, 16f)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { rightMargin = dp(6) }
                setOnClickListener {
                    selectedAiProvider = code
                    rebuildAiProviderChips()
                    refreshAiSaveButtonState()
                }
            })
        }
    }

    private fun refreshAiSaveButtonState() {
        if (!::aiSaveBtn.isInitialized || !::aiModelInput.isInitialized) return
        val canSave = AiConfigPolicy.canSave(selectedAiProvider, aiModelInput.text.toString())
        aiSaveBtn.isEnabled = canSave
        aiSaveBtn.alpha = if (canSave) 1.0f else 0.45f
        aiSaveBtn.text = if (canSave) "Simpan AI Provider" else "Pilih Model Dulu untuk Simpan"
    }

    private fun openOpenRouterModelPickerDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(8))
            setBackgroundColor(Color.parseColor(UI.BG))
        }

        val searchInput = makeInput("Cari model (gemini, claude, gpt, llama, qwen, deepseek)...", "", InputType.TYPE_CLASS_TEXT)
        container.addView(searchInput)

        val filterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        }
        val freeOnlyCheck = CheckBox(this).apply {
            text = "Gratis (:free)"
            setTextColor(Color.parseColor(UI.INK))
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        var fetchJob: Job? = null
        lateinit var dialog: AlertDialog
        val dialogStatusTv = TextView(this).apply {
            text = "Memuat katalog model live dari OpenRouter..."
            setTextColor(Color.parseColor(UI.MUTED))
            textSize = 11.5f
            setPadding(0, 0, 0, dp(8))
        }
        val listHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun renderModelList(models: List<OpenRouterModelItemDto>, err: String?) {
            listHolder.removeAllViews()
            if (!err.isNullOrBlank() && models.isEmpty()) {
                dialogStatusTv.text = err
                dialogStatusTv.setTextColor(Color.parseColor(UI.AMBER_TEXT))
                return
            }
            if (models.isEmpty()) {
                dialogStatusTv.text = "Tidak ada model cocok. Coba kata kunci lain atau ketik slug manual."
                dialogStatusTv.setTextColor(Color.parseColor(UI.MUTED))
                return
            }
            val currentSlug = aiModelInput.text.toString().trim()
            dialogStatusTv.text = "Menampilkan ${models.size} model — tap salah satu untuk memilih"
            dialogStatusTv.setTextColor(Color.parseColor(UI.MUTED))

            for (item in models) {
                val isSelected = item.id.equals(currentSlug, ignoreCase = true)
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    background = outlinedCard(
                        if (isSelected) UI.TEAL_SOFT else UI.CARD,
                        if (isSelected) UI.TEAL else UI.BORDER,
                        10f,
                    )
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6) }
                    setOnClickListener {
                        selectedAiProvider = "openrouter"
                        rebuildAiProviderChips()
                        aiModelInput.setText(item.id)
                        refreshAiSaveButtonState()
                        dialog.dismiss()
                    }
                }

                val topRow = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                topRow.addView(TextView(this).apply {
                    text = item.name.ifBlank { item.id }
                    setTextColor(Color.parseColor(UI.INK))
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        rightMargin = dp(8)
                    }
                })
                val priceLabel = AiConfigPolicy.formatPricingBadge(item)
                if (priceLabel.isNotEmpty()) {
                    topRow.addView(TextView(this).apply {
                        text = priceLabel
                        textSize = 10.5f
                        typeface = Typeface.create("sans-serif-medium", if (item.isFree) Typeface.BOLD else Typeface.NORMAL)
                        setTextColor(Color.parseColor(if (item.isFree) UI.GREEN_TEXT else UI.MUTED))
                        background = outlinedCard(
                            if (item.isFree) UI.GREEN_BG else UI.BG,
                            if (item.isFree) "#A7F3D0" else UI.BORDER,
                            8f,
                        )
                        setPadding(dp(6), dp(2), dp(6), dp(2))
                    })
                }
                card.addView(topRow)

                val metaParts = buildList {
                    add(item.id)
                    val ctxText = AiConfigPolicy.formatContextLength(item.contextLength)
                    if (ctxText.isNotEmpty()) add(ctxText)
                }
                card.addView(TextView(this).apply {
                    text = metaParts.joinToString("  •  ")
                    setTextColor(Color.parseColor(UI.TEAL))
                    textSize = 11f
                    typeface = Typeface.MONOSPACE
                    setPadding(0, dp(4), 0, 0)
                })
                listHolder.addView(card)
            }
        }

        fun loadModels(refresh: Boolean = false, debounceMs: Long = 0L) {
            fetchJob?.cancel()
            fetchJob = scope.launch {
                if (debounceMs > 0L) delay(debounceMs)
                val q = searchInput.text.toString().trim()
                val freeOnly = freeOnlyCheck.isChecked
                dialogStatusTv.text = "Memuat katalog OpenRouter..."
                dialogStatusTv.setTextColor(Color.parseColor(UI.MUTED))
                val res = withContext(Dispatchers.IO) {
                    runCatching { api.listOpenRouterModels(q = q, freeOnly = freeOnly, limit = 80, refresh = refresh) }
                }
                res.onSuccess { dto ->
                    renderModelList(dto.models, dto.error)
                }.onFailure { err ->
                    renderModelList(emptyList(), "Gagal memuat katalog OpenRouter: ${err.message}")
                }
            }
        }

        val reloadBtn = makeSecondaryButton("↻ Muat Ulang") {
            loadModels(refresh = true)
        }.apply {
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(dp(116), dp(36))
        }
        filterRow.addView(freeOnlyCheck)
        filterRow.addView(reloadBtn)
        container.addView(filterRow)
        container.addView(dialogStatusTv)

        val listScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(360),
            )
            addView(listHolder)
        }
        container.addView(listScroll)

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                loadModels(refresh = false, debounceMs = 280L)
            }
        })
        freeOnlyCheck.setOnCheckedChangeListener { _, _ ->
            loadModels(refresh = false)
        }

        dialog = AlertDialog.Builder(this)
            .setTitle("Pilih Model OpenRouter")
            .setView(container)
            .setNegativeButton("Tutup", null)
            .create()
        dialog.setOnDismissListener { fetchJob?.cancel() }
        dialog.show()
        loadModels(refresh = false)
    }

    private fun applyAiConfigBadge(provider: String, model: String, hasKey: Boolean, masked: String) {
        val activeOnline = provider != "deterministic" && hasKey && model.isNotBlank()
        aiConfigBadgeTv.text = when {
            activeOnline -> "✓ Aktif: ${provider.uppercase()} • $model ($masked)"
            provider == "deterministic" -> "● Mode Lokal (Deterministic Rp 0) — pilih OpenRouter untuk AI penuh"
            model.isBlank() -> "● ${provider.uppercase()} dipilih — model belum dipilih (wajib pilih dulu)"
            else -> "● ${provider.uppercase()} dipilih ($model), tapi API key belum diisi"
        }
        aiConfigBadgeTv.setTextColor(Color.parseColor(if (activeOnline) UI.GREEN_TEXT else UI.AMBER_TEXT))
        aiConfigBadgeTv.background = outlinedCard(
            if (activeOnline) UI.GREEN_BG else UI.AMBER_BG,
            if (activeOnline) "#A7F3D0" else "#FDE68A",
            10f,
        )
    }

    private fun loadAdminAiConfigIfAuthorized() {
        if (!::aiConfigCard.isInitialized) return
        val isAdmin = prefs.isLoggedIn() && prefs.userRole.equals("admin", ignoreCase = true)
        aiConfigCard.visibility = if (isAdmin) View.VISIBLE else View.GONE
        if (!isAdmin) return
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { api.getAiConfig() } }
            res.onSuccess { dto ->
                selectedAiProvider = dto.provider
                rebuildAiProviderChips()
                if (aiModelInput.text.isNullOrBlank()) {
                    aiModelInput.setText(dto.model)
                }
                applyAiConfigBadge(dto.provider, dto.model, dto.hasApiKey, dto.apiKeyMasked)
                refreshAiSaveButtonState()
            }
        }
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
        val screenReaderOn = ChatScreenReaderService.isEnabled(this)
        val notifReaderOn = ChatNotificationListenerService.isEnabled(this)
        val autoReadOn = screenReaderOn || notifReaderOn
        val micOn = isMicGranted()

        checklistRow.removeAllViews()
        val steps = listOf(
            "Login" to loggedIn,
            "Sync" to synced,
            "IME" to imeOn,
            "Baca" to autoReadOn,
            "Mic" to micOn,
        )
        for ((label, done) in steps) {
            checklistRow.addView(TextView(this).apply {
                text = if (done) "✓ $label" else "• $label"
                setTextColor(Color.parseColor(if (done) UI.GREEN_TEXT else UI.MUTED))
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                background = outlinedCard(if (done) UI.GREEN_BG else UI.CARD, if (done) "#A7F3D0" else UI.BORDER, 16f)
                setPadding(dp(4), dp(6), dp(4), dp(6))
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

        autoReadBadgeTv.text = when {
            screenReaderOn -> "✓ Auto-Baca Layar Chat aktif (AI langsung baca WA/AnyChat/IG)"
            notifReaderOn -> "✓ Auto-Baca Notifikasi aktif (aktifkan Baca Layar agar chat lama juga terbaca)"
            else -> "● Auto-Baca Chat belum aktif — aktifkan Baca Layar agar CS 0 copy-paste"
        }
        autoReadBadgeTv.setTextColor(Color.parseColor(if (autoReadOn) UI.GREEN_TEXT else UI.AMBER_TEXT))
        autoReadBadgeTv.background = outlinedCard(if (autoReadOn) UI.GREEN_BG else UI.AMBER_BG, if (autoReadOn) "#A7F3D0" else "#FDE68A", 10f)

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
