package id.osee.smartcsime.ime

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import id.osee.smartcsime.audio.VoiceAudioManager
import id.osee.smartcsime.data.ActiveConversationDto
import id.osee.smartcsime.data.ApiClient
import id.osee.smartcsime.data.AuthPrefs
import id.osee.smartcsime.data.LocalFaq
import id.osee.smartcsime.data.LocalFaqStore
import id.osee.smartcsime.data.TokenRevokedException
import id.osee.smartcsime.data.TtsResponseDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar

class SmartCsImeService : InputMethodService() {
    private enum class DrawerMode { QWERTY, FAQ, VOICE, TONE }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var prefs: AuthPrefs
    private lateinit var faqStore: LocalFaqStore
    private lateinit var api: ApiClient
    private lateinit var audioManager: VoiceAudioManager
    private lateinit var clipboardManager: ClipboardManager
    private val clipboardGate = ClipboardTriggerGate(freshWindowMs = 30_000L)

    private var currentEditor: EditorSnapshot? = null
    private var sensitiveLocked: Boolean = false
    private var drawerMode: DrawerMode = DrawerMode.QWERTY
    private var shiftOn: Boolean = false
    private var symbolsMode: Boolean = false
    private var cachedFaqs: List<LocalFaq> = emptyList()
    private var activeSlashLen: Int = 0

    // Voice drawer state
    private var lastTtsMeta: TtsResponseDto? = null
    private var lastOggFile: File? = null
    private var isRecording: Boolean = false

    // Root views
    private lateinit var rootContainer: LinearLayout
    private lateinit var toolbarRow: LinearLayout
    private lateinit var safeBanner: TextView
    private lateinit var candidateStrip: LinearLayout
    private lateinit var previewOverlay: LinearLayout
    private lateinit var previewText: TextView
    private lateinit var zone3Host: FrameLayout
    private lateinit var qwertyContainer: LinearLayout
    private lateinit var drawerContainer: LinearLayout
    private lateinit var personaBadgeBtn: TextView

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (isInputViewShown) {
            maybeTriggerClipboardRecall(manual = false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = AuthPrefs(this)
        faqStore = LocalFaqStore(this)
        api = ApiClient(prefs) {
            faqStore.wipeAll()
            cachedFaqs = emptyList()
            scope.launch {
                Toast.makeText(this@SmartCsImeService, "Sesi CS dicabut admin. Silakan login ulang.", Toast.LENGTH_LONG).show()
            }
        }
        audioManager = VoiceAudioManager(this)
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager.addPrimaryClipChangedListener(clipListener)
        cachedFaqs = faqStore.getAllActive()
    }

    override fun onDestroy() {
        clipboardManager.removePrimaryClipChangedListener(clipListener)
        audioManager.release()
        scope.cancel()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }

        // Zona 1: Action Toolbar (44dp)
        toolbarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44))
        }
        buildToolbar()
        rootContainer.addView(toolbarRow)

        // Sensitive Field Lock Banner (replaces Toolbar + Candidate Strip on passwords/OTP/banking)
        safeBanner = TextView(this).apply {
            text = "Mode Aman — AI & Clipboard Nonaktif"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 12f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            visibility = View.GONE
        }
        rootContainer.addView(safeBanner)

        // Zona 2: Smart Candidate Strip (expandable when suggestions or slash matches exist)
        candidateStrip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        rootContainer.addView(candidateStrip)

        // Full-text Long-Press Preview Overlay
        previewOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#1E293B"))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            visibility = View.GONE
        }
        previewText = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        val closePreviewBtn = makePillButton("Tutup Preview", "#334155", Color.WHITE) {
            previewOverlay.visibility = View.GONE
        }
        previewOverlay.addView(previewText)
        previewOverlay.addView(closePreviewBtn)
        rootContainer.addView(previewOverlay)

        // Zona 3: QWERTY or Switchable Drawer (FAQ / Voice / Tone)
        zone3Host = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        qwertyContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        drawerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        rebuildQwertyKeys()
        zone3Host.addView(qwertyContainer)
        zone3Host.addView(drawerContainer)
        rootContainer.addView(zone3Host)

        return rootContainer
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentEditor = SensitiveFieldGuard.fromEditorInfo(info)
        sensitiveLocked = SensitiveFieldGuard.isSensitive(currentEditor)
        activeSlashLen = 0
        previewOverlay.visibility = View.GONE

        if (sensitiveLocked) {
            toolbarRow.visibility = View.GONE
            candidateStrip.visibility = View.GONE
            safeBanner.visibility = View.VISIBLE
            switchDrawer(DrawerMode.QWERTY)
            return
        }

        safeBanner.visibility = View.GONE
        toolbarRow.visibility = View.VISIBLE
        refreshPersonaBadge()
        cachedFaqs = faqStore.getAllActive()
        backgroundDeltaSync()
        maybeTriggerClipboardRecall(manual = false)
    }

    private fun buildToolbar() {
        toolbarRow.removeAllViews()
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        strip.addView(makeToolbarChip("Recall", "#059669") { maybeTriggerClipboardRecall(manual = true) })

        personaBadgeBtn = makeToolbarChip(activePersonaLabel(), activePersonaColor()) {
            toggleDrawer(DrawerMode.VOICE)
        }
        strip.addView(personaBadgeBtn)

        strip.addView(makeToolbarChip("FAQ", "#0284C7") { toggleDrawer(DrawerMode.FAQ) })
        strip.addView(makeToolbarChip("Nada", "#7C3AED") { toggleDrawer(DrawerMode.TONE) })

        scroll.addView(strip)
        toolbarRow.addView(scroll)

        // Mandatory 1-Tap Globe Switch Button back to Gboard / default keyboard
        val globeBtn = makeToolbarChip("Gboard", "#334155") { switchBackToDefaultKeyboard() }
        toolbarRow.addView(globeBtn)
    }

    private fun refreshPersonaBadge() {
        if (!::personaBadgeBtn.isInitialized) return
        personaBadgeBtn.text = "VN: ${activePersonaLabel()}"
        personaBadgeBtn.background = roundedBg(activePersonaColor(), 18f)
    }

    private fun activePersonaLabel(): String {
        val list = prefs.getPersonas()
        val selected = list.firstOrNull { it.id == prefs.activePersonaId } ?: list.firstOrNull()
        return selected?.label ?: "CS-W"
    }

    private fun activePersonaColor(): String {
        val list = prefs.getPersonas()
        val selected = list.firstOrNull { it.id == prefs.activePersonaId } ?: list.firstOrNull()
        return selected?.badgeColorHex ?: "#EC4899"
    }

    private fun switchBackToDefaultKeyboard() {
        val switched = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            switchToPreviousInputMethod()
        } else {
            @Suppress("DEPRECATION")
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            val token = window?.window?.attributes?.token
            if (token != null) imm.switchToLastInputMethod(token) else false
        }
        if (!switched) {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        }
    }

    private fun toggleDrawer(target: DrawerMode) {
        if (drawerMode == target) {
            switchDrawer(DrawerMode.QWERTY)
        } else {
            switchDrawer(target)
        }
    }

    private fun switchDrawer(mode: DrawerMode) {
        drawerMode = mode
        if (mode == DrawerMode.QWERTY) {
            drawerContainer.visibility = View.GONE
            qwertyContainer.visibility = View.VISIBLE
            return
        }
        qwertyContainer.visibility = View.GONE
        drawerContainer.visibility = View.VISIBLE
        drawerContainer.removeAllViews()
        when (mode) {
            DrawerMode.FAQ -> renderFaqDrawer()
            DrawerMode.VOICE -> renderVoiceDrawer()
            DrawerMode.TONE -> renderToneDrawer()
            DrawerMode.QWERTY -> Unit
        }
    }

    // === Zona 2: Smart Recall & Offline Slash Candidate Strip ===
    private fun maybeTriggerClipboardRecall(manual: Boolean) {
        if (sensitiveLocked) return
        if (!prefs.isLoggedIn()) {
            if (manual) showStatusStrip("Login dulu di aplikasi OSEE Smart CS Keyboard.")
            return
        }
        val allowed = prefs.getAllowedPackages()
        val desc = clipboardManager.primaryClipDescription
        val hasPlain = desc?.hasMimeType("text/plain") == true
        val ts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && desc != null) desc.timestamp else System.currentTimeMillis()

        if (!manual) {
            val ok = clipboardGate.shouldReadClipboard(
                editor = currentEditor,
                allowedPackages = allowed,
                hasPlainText = hasPlain,
                clipTimestampMs = ts,
                nowMs = System.currentTimeMillis(),
            )
            if (!ok) return
        } else if (!SensitiveFieldGuard.isAiAndClipboardAllowed(currentEditor, allowed)) {
            showStatusStrip("Recall diblokir di aplikasi ini (hanya aktif di WA/AnyChat/IG/Telegram).")
            return
        }

        val clipText = clipboardManager.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (clipText.length < 3) {
            if (manual) showStatusStrip("Copy dulu pesan peserta lalu tekan Recall.")
            return
        }
        clipboardGate.markConsumed(ts)
        showStatusStrip("Mencari saran FAQ...")

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { api.recall(clipText, topK = 3) }
            }
            result.onSuccess { resp ->
                if (resp.candidates.isEmpty()) {
                    showStatusStrip("Belum ada FAQ cocok.")
                } else {
                    renderCandidateCards(
                        resp.candidates.map {
                            Triple(it.title, it.answerText, "${it.shortcut} (${(it.score * 100).toInt()}%)")
                        },
                        faqIds = resp.candidates.map { it.faqId },
                    )
                }
            }.onFailure { err ->
                // Offline fallback: search Room/SQLite local cache immediately
                val localMatches = SlashMatcher.searchOffline(cachedFaqs, clipText, limit = 3)
                if (localMatches.isNotEmpty()) {
                    renderCandidateCards(
                        localMatches.map { Triple(it.title, it.answerText, "${it.shortcut} (Offline)") },
                        faqIds = localMatches.map { it.id },
                    )
                } else {
                    val msg = if (err is TokenRevokedException) "Akses dicabut admin." else "Offline — gunakan tab FAQ lokal."
                    showStatusStrip(msg)
                }
            }
        }
    }

    private fun checkOfflineSlashTrigger() {
        if (sensitiveLocked) return
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(48, 0)?.toString().orEmpty()
        val token = SlashMatcher.extractTrailingSlashToken(before)
        if (token == null) {
            if (activeSlashLen > 0) {
                activeSlashLen = 0
                candidateStrip.visibility = View.GONE
            }
            return
        }
        activeSlashLen = token.length
        val matches = SlashMatcher.searchOffline(cachedFaqs, token, limit = 3)
        if (matches.isEmpty()) {
            candidateStrip.visibility = View.GONE
            return
        }
        renderCandidateCards(
            matches.map { Triple(it.title, it.answerText, "${it.shortcut} (Offline)") },
            faqIds = matches.map { it.id },
        )
    }

    private fun showStatusStrip(msg: String) {
        candidateStrip.removeAllViews()
        candidateStrip.visibility = View.VISIBLE
        candidateStrip.addView(
            TextView(this).apply {
                text = msg
                setTextColor(Color.parseColor("#CBD5E1"))
                textSize = 12f
                setPadding(dp(8), dp(6), dp(8), dp(6))
            }
        )
    }

    private fun renderCandidateCards(items: List<Triple<String, String, String>>, faqIds: List<String>) {
        candidateStrip.removeAllViews()
        candidateStrip.visibility = View.VISIBLE
        items.forEachIndexed { idx, (title, rawAnswer, badge) ->
            val resolvedAnswer = SlashMatcher.resolveVariables(
                rawAnswer,
                prefs.userName,
                Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
            )
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg("#1E293B", 10f)
                setPadding(dp(8), dp(6), dp(6), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(4) }
            }
            val textCol = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            textCol.addView(TextView(this).apply {
                text = "$badge • $title"
                setTextColor(Color.parseColor("#34D399"))
                textSize = 11f
                setTypeface(null, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(this).apply {
                text = resolvedAnswer
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            // Long-press full preview inside keyboard
            textCol.setOnLongClickListener {
                previewText.text = resolvedAnswer
                previewOverlay.visibility = View.VISIBLE
                true
            }
            textCol.setOnClickListener { insertTextReplacingSlash(resolvedAnswer) }

            val insertBtn = makePillButton("Sisip", "#10B981", Color.parseColor("#020617")) {
                insertTextReplacingSlash(resolvedAnswer)
            }
            val vnBtn = makePillButton("VN", "#EC4899", Color.WHITE) {
                switchDrawer(DrawerMode.VOICE)
                triggerTextToVoiceNote(resolvedAnswer, faqIds.getOrNull(idx))
            }

            card.addView(textCol)
            card.addView(insertBtn)
            card.addView(vnBtn)
            candidateStrip.addView(card)
        }
    }

    private fun insertTextReplacingSlash(text: String) {
        val ic = currentInputConnection ?: return
        if (activeSlashLen > 0) {
            ic.deleteSurroundingText(activeSlashLen, 0)
            activeSlashLen = 0
        }
        ic.commitText(text, 1)
        candidateStrip.visibility = View.GONE
        switchDrawer(DrawerMode.QWERTY)
    }

    // === Zona 3 Drawer A: Offline FAQ Browser ===
    private fun renderFaqDrawer(categoryFilter: String = "semua") {
        drawerContainer.removeAllViews()
        val cats = listOf("semua", "pendaftaran", "jadwal", "pembayaran", "teknis", "komplain")
        val chipRow = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val inner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (cat in cats) {
            val bg = if (cat == categoryFilter) "#0284C7" else "#1E293B"
            inner.addView(makeToolbarChip(cat.replaceFirstChar { it.uppercase() }, bg) {
                renderFaqDrawer(cat)
            })
        }
        inner.addView(makeToolbarChip("QWERTY", "#334155") { switchDrawer(DrawerMode.QWERTY) })
        chipRow.addView(inner)
        drawerContainer.addView(chipRow)

        val listScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(200))
        }
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val items = cachedFaqs.filter { categoryFilter == "semua" || it.category.equals(categoryFilter, true) }
        if (items.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = "Belum ada FAQ tersinkronisasi. Buka aplikasi OSEE Smart CS Keyboard → Sync FAQ."
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
                setPadding(dp(8), dp(12), dp(8), dp(12))
            })
        } else {
            for (faq in items) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = roundedBg("#1E293B", 8f)
                    setPadding(dp(8), dp(6), dp(6), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(4) }
                }
                val col = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                col.addView(TextView(this).apply {
                    text = "${faq.shortcut} • ${faq.title}"
                    setTextColor(Color.parseColor("#38BDF8"))
                    textSize = 12f
                    setTypeface(null, Typeface.BOLD)
                })
                col.addView(TextView(this).apply {
                    text = faq.answerText
                    setTextColor(Color.parseColor("#CBD5E1"))
                    textSize = 11f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                row.addView(col)
                row.addView(makePillButton("Sisip", "#10B981", Color.parseColor("#020617")) {
                    insertTextReplacingSlash(faq.answerText)
                })
                row.addView(makePillButton("VN", "#EC4899", Color.WHITE) {
                    switchDrawer(DrawerMode.VOICE)
                    triggerTextToVoiceNote(faq.answerText, faq.id)
                })
                listBox.addView(row)
            }
        }
        listScroll.addView(listBox)
        drawerContainer.addView(listScroll)
    }

    // === Zona 3 Drawer B: Voice Note Persona Studio (STT→TTS, TTS, Preview, AnyChat Direct + Share) ===
    private fun renderVoiceDrawer(statusMessage: String = "Tahan tombol Mic untuk bicara atau ubah teks chat jadi VN.") {
        drawerContainer.removeAllViews()
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(230))
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Persona Switcher Row
        val personas = prefs.getPersonas()
        val pRow = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val pInner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (p in personas) {
            val selected = p.id == prefs.activePersonaId
            val bg = if (selected) p.badgeColorHex else "#1E293B"
            pInner.addView(makeToolbarChip(p.label, bg) {
                prefs.activePersonaId = p.id
                refreshPersonaBadge()
                renderVoiceDrawer("Persona aktif: ${p.label}")
            })
        }
        pInner.addView(makeToolbarChip("QWERTY", "#334155") { switchDrawer(DrawerMode.QWERTY) })
        pRow.addView(pInner)
        box.addView(pRow)

        val statusTv = TextView(this).apply {
            text = statusMessage
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        box.addView(statusTv)

        // Action Row: Hold-to-Record Mic + Convert Input Draft to VN
        val recRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val micBtn = Button(this).apply {
            text = "Tahan & Bicara (STT -> ${activePersonaLabel()})"
            setTextColor(Color.WHITE)
            textSize = 12f
            background = roundedBg("#EC4899", 12f)
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { rightMargin = dp(6) }
            setOnTouchListener { _, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        startVoiceRecording(statusTv)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        finishVoiceRecordingAndConvert(statusTv)
                        true
                    }
                    else -> false
                }
            }
        }
        val draftToVnBtn = makePillButton("Teks -> VN", "#0284C7", Color.WHITE) {
            val draft = readCurrentInputText()
            if (draft.isBlank()) {
                statusTv.text = "Kotak ketik masih kosong. Ketik teks dulu atau pilih FAQ."
            } else {
                triggerTextToVoiceNote(draft, null)
            }
        }
        recRow.addView(micBtn)
        recRow.addView(draftToVnBtn)
        box.addView(recRow)

        // Mini Preview Player & Dual Delivery (Mode A: AnyChat Direct OGG Opus, Mode B: Universal Share)
        val meta = lastTtsMeta
        val ogg = lastOggFile
        if (meta != null && ogg != null && ogg.exists()) {
            val previewBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg("#1E293B", 10f)
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) }
            }
            previewBox.addView(TextView(this).apply {
                text = "Siap kirim (${meta.durationMs / 1000.0}s • ${meta.provider}): ${meta.cleanedTranscript ?: meta.normalizedText}"
                setTextColor(Color.parseColor("#E2E8F0"))
                textSize = 11f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            val controls = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) }
            }
            lateinit var playBtn: TextView
            playBtn = makePillButton("Play Preview", "#10B981", Color.parseColor("#020617")) {
                audioManager.togglePreview(ogg) { playing ->
                    playBtn.text = if (playing) "Stop" else "Play Preview"
                }
            }
            val directAnyChatBtn = makePillButton("Kirim VN (AnyChat)", "#F59E0B", Color.parseColor("#020617")) {
                loadAndShowAnyChatRecipients(box, meta.audioId, statusTv)
            }
            val shareFallbackBtn = makePillButton("Share WA/App", "#38BDF8", Color.parseColor("#020617")) {
                audioManager.shareAudioUniversal(ogg, currentEditor?.packageName)
            }
            controls.addView(playBtn)
            controls.addView(directAnyChatBtn)
            controls.addView(shareFallbackBtn)
            previewBox.addView(controls)
            box.addView(previewBox)
        }

        scroll.addView(box)
        drawerContainer.addView(scroll)
    }

    private fun startVoiceRecording(statusTv: TextView) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            statusTv.text = "Izin Mic belum aktif. Buka aplikasi OSEE Smart CS Keyboard -> Izinkan Mic."
            return
        }
        runCatching {
            audioManager.startRecording()
            isRecording = true
            statusTv.text = "Merekam suara... lepas tombol untuk konversi ke ${activePersonaLabel()}"
        }.onFailure {
            isRecording = false
            statusTv.text = "Gagal mulai rekam mic: ${it.message}"
        }
    }

    private fun finishVoiceRecordingAndConvert(statusTv: TextView) {
        if (!isRecording) return
        isRecording = false
        val recFile = audioManager.stopRecording()
        if (recFile == null) {
            statusTv.text = "Rekaman terlalu pendek. Tahan tombol minimal 1 detik."
            return
        }
        statusTv.text = "Mengonversi suara (STT -> ${activePersonaLabel()} OGG Opus)..."
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val dto = api.sttToTts(recFile, prefs.activePersonaId)
                    val ogg = File(audioManager.voiceCacheDir(), "${dto.audioId}.ogg")
                    api.downloadAudio(dto.downloadUrl, ogg)
                    Pair(dto, ogg)
                }
            }
            recFile.delete()
            res.onSuccess { (dto, ogg) ->
                lastTtsMeta = dto
                lastOggFile = ogg
                renderVoiceDrawer("Voice Note siap (${dto.latencyMs} ms)! Tekan Play untuk cek sebelum kirim.")
            }.onFailure {
                renderVoiceDrawer("Gagal konversi suara: ${it.message}")
            }
        }
    }

    private fun triggerTextToVoiceNote(text: String, faqId: String?) {
        renderVoiceDrawer("Generating Voice Note (${activePersonaLabel()})...")
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val dto = api.synthesizeTts(text, prefs.activePersonaId, faqId)
                    val ogg = File(audioManager.voiceCacheDir(), "${dto.audioId}.ogg")
                    api.downloadAudio(dto.downloadUrl, ogg)
                    Pair(dto, ogg)
                }
            }
            res.onSuccess { (dto, ogg) ->
                lastTtsMeta = dto
                lastOggFile = ogg
                val cacheTag = if (dto.cacheHit) "Cache HIT" else "${dto.latencyMs} ms"
                renderVoiceDrawer("Voice Note siap ($cacheTag)! Tekan Play atau Kirim VN.")
            }.onFailure {
                renderVoiceDrawer("Gagal generate VN: ${it.message}")
            }
        }
    }

    private fun loadAndShowAnyChatRecipients(container: LinearLayout, audioId: String, statusTv: TextView) {
        statusTv.text = "Memuat 5 chat aktif terakhir dari AnyChat.one..."
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { api.listActiveConversations(5) } }
            res.onSuccess { convs ->
                if (convs.isEmpty()) {
                    statusTv.text = "Belum ada chat aktif di webhook AnyChat. Gunakan 'Share WA/App'."
                    return@onSuccess
                }
                statusTv.text = "Pilih peserta tujuan Voice Note (Native OGG Opus):"
                for (c in convs) {
                    container.addView(makeConversationRow(c) {
                        sendDirectVoice(audioId, c, statusTv)
                    })
                }
            }.onFailure {
                statusTv.text = "Gagal muat chat AnyChat: ${it.message}"
            }
        }
    }

    private fun makeConversationRow(c: ActiveConversationDto, onClick: () -> Unit): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg("#0F172A", 8f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
            addView(TextView(context).apply {
                text = "${c.contactName} (${c.phoneMasked}) — ${c.lastSnippet}"
                setTextColor(Color.WHITE)
                textSize = 11f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(makePillButton("Kirim", "#10B981", Color.parseColor("#020617"), onClick))
        }
    }

    private fun sendDirectVoice(audioId: String, conv: ActiveConversationDto, statusTv: TextView) {
        statusTv.text = "Mengirim native Voice Note ke ${conv.contactName}..."
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { api.sendVoiceDirect(audioId, conv.externalConvId) } }
            res.onSuccess {
                renderVoiceDrawer("Terkirim ke ${conv.contactName} (${it.status} via ${it.channel})!")
            }.onFailure {
                statusTv.text = "Gagal kirim Direct VN: ${it.message}"
            }
        }
    }

    // === Zona 3 Drawer C: AI Tone Humanizer ===
    private fun renderToneDrawer() {
        drawerContainer.removeAllViews()
        val draft = readCurrentInputText()
        val statusTv = TextView(this).apply {
            text = if (draft.isBlank()) "Ketik poin kasar di kotak chat dulu, lalu pilih nada." else "Draf: \"$draft\""
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 12f
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }
        drawerContainer.addView(statusTv)

        val tones = listOf(
            "ramah_hangat" to "Ramah & Hangat",
            "santai_wa" to "Santai WA",
            "formal" to "Formal",
            "singkat" to "Singkat Padat",
        )
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((code, label) in tones) {
            row.addView(makeToolbarChip(label, "#7C3AED") {
                val cur = readCurrentInputText()
                if (cur.isBlank()) {
                    statusTv.text = "Kotak ketik masih kosong."
                    return@makeToolbarChip
                }
                statusTv.text = "Merapikan nada ($label)..."
                scope.launch {
                    val res = withContext(Dispatchers.IO) { runCatching { api.humanize(cur, code) } }
                    res.onSuccess { dto ->
                        replaceCurrentInputText(dto.rewrittenText)
                        switchDrawer(DrawerMode.QWERTY)
                    }.onFailure {
                        statusTv.text = "Gagal rapikan nada: ${it.message}"
                    }
                }
            })
        }
        row.addView(makeToolbarChip("QWERTY", "#334155") { switchDrawer(DrawerMode.QWERTY) })
        drawerContainer.addView(row)
    }

    private fun readCurrentInputText(): String {
        val ic = currentInputConnection ?: return ""
        val extracted = ic.getExtractedText(ExtractedTextRequest(), 0)?.text?.toString()
        if (!extracted.isNullOrBlank()) return extracted.trim()
        val before = ic.getTextBeforeCursor(500, 0)?.toString().orEmpty()
        val after = ic.getTextAfterCursor(500, 0)?.toString().orEmpty()
        return (before + after).trim()
    }

    private fun replaceCurrentInputText(newText: String) {
        val ic = currentInputConnection ?: return
        ic.beginBatchEdit()
        ic.deleteSurroundingText(1000, 1000)
        ic.commitText(newText, 1)
        ic.endBatchEdit()
    }

    private fun backgroundDeltaSync() {
        if (!prefs.isLoggedIn()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val dto = api.syncBootstrap(prefs.syncVersion)
                if (dto.faqs.isNotEmpty()) {
                    faqStore.applyDelta(dto.faqs)
                    cachedFaqs = faqStore.getAllActive()
                }
            }
        }
    }

    // === Zona 3 Default: Ergonomic 4-Row QWERTY / Symbols Keyboard ===
    private fun rebuildQwertyKeys() {
        qwertyContainer.removeAllViews()
        val rows = if (!symbolsMode) {
            listOf(
                listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p"),
                listOf("a", "s", "d", "f", "g", "h", "j", "k", "l"),
                listOf("SHIFT", "z", "x", "c", "v", "b", "n", "m", "DEL"),
                listOf("123", "/", ",", "SPACE", ".", "ENTER"),
            )
        } else {
            listOf(
                listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0"),
                listOf("@", "#", "Rp", "_", "&", "-", "+", "(", ")", "/"),
                listOf("ABC", "*", "\"", "'", ":", ";", "!", "?", "DEL"),
                listOf("ABC", "/", ",", "SPACE", ".", "ENTER"),
            )
        }

        for (keys in rows) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(48),
                ).apply { topMargin = dp(4) }
            }
            for (k in keys) {
                val weight = when (k) {
                    "SPACE" -> 3.6f
                    "SHIFT", "DEL", "123", "ABC", "ENTER" -> 1.45f
                    else -> 1f
                }
                val label = when (k) {
                    "SHIFT" -> if (shiftOn) "⇧●" else "⇧"
                    "DEL" -> "⌫"
                    "SPACE" -> "Spasi"
                    "ENTER" -> "↵"
                    else -> if (!symbolsMode && shiftOn && k.length == 1) k.uppercase() else k
                }
                val bg = when (k) {
                    "ENTER" -> "#059669"
                    "SHIFT", "DEL", "123", "ABC" -> "#334155"
                    "/" -> "#0E7490"
                    else -> "#1E293B"
                }
                val keyBtn = TextView(this).apply {
                    text = label
                    setTextColor(Color.WHITE)
                    textSize = if (k == "SPACE") 13f else 16f
                    gravity = Gravity.CENTER
                    background = roundedBg(bg, 8f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                        leftMargin = dp(2)
                        rightMargin = dp(2)
                    }
                    setOnClickListener { handleKeyTap(k) }
                }
                rowLayout.addView(keyBtn)
            }
            qwertyContainer.addView(rowLayout)
        }
    }

    private fun handleKeyTap(key: String) {
        val ic = currentInputConnection ?: return
        when (key) {
            "SHIFT" -> {
                shiftOn = !shiftOn
                rebuildQwertyKeys()
            }
            "123" -> {
                symbolsMode = true
                rebuildQwertyKeys()
            }
            "ABC" -> {
                symbolsMode = false
                rebuildQwertyKeys()
            }
            "DEL" -> {
                ic.deleteSurroundingText(1, 0)
                checkOfflineSlashTrigger()
            }
            "SPACE" -> {
                ic.commitText(" ", 1)
                activeSlashLen = 0
                candidateStrip.visibility = View.GONE
            }
            "ENTER" -> {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            }
            else -> {
                val out = if (!symbolsMode && shiftOn && key.length == 1) key.uppercase() else key
                ic.commitText(out, 1)
                if (shiftOn) {
                    shiftOn = false
                    rebuildQwertyKeys()
                }
                checkOfflineSlashTrigger()
            }
        }
    }

    // === UI Helpers ===
    private fun makeToolbarChip(label: String, hexColor: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 11.5f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = roundedBg(hexColor, 18f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(34),
            ).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun makePillButton(label: String, hexColor: String, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(textColor)
            textSize = 11f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            background = roundedBg(hexColor, 8f)
            setPadding(dp(8), dp(6), dp(8), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(4) }
            setOnClickListener { onClick() }
        }
    }

    private fun roundedBg(hexColor: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setColor(Color.parseColor(hexColor))
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
