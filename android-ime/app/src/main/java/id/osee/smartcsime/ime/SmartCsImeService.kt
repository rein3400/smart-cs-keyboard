package id.osee.smartcsime.ime

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputMethodManager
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
import id.osee.smartcsime.data.ChatTurnDto
import id.osee.smartcsime.data.LocalFaq
import id.osee.smartcsime.data.LocalFaqStore
import id.osee.smartcsime.data.SuggestedReplyDto
import id.osee.smartcsime.data.TokenRevokedException
import id.osee.smartcsime.data.TtsResponseDto
import id.osee.smartcsime.reader.ChatContextSnapshot
import id.osee.smartcsime.reader.ChatContextStore
import id.osee.smartcsime.reader.ChatMessageItem
import id.osee.smartcsime.reader.ChatScreenReaderService
import id.osee.smartcsime.reader.SmartSuggestMatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Calendar

/**
 * OSEE Smart CS AI Keyboard (v1.1.0) — Material You Charcoal aesthetic,
 * 3D tactile keycaps with pressed highlight & haptics, Gboard staggered QWERTY,
 * hold-to-repeat backspace, double-tap Caps Lock + AutoCap, warm CS emoji strip,
 * multi-bubble splitting queue, offline FAQ search, Tone Humanizer, and Voice Note Persona Studio.
 */
class SmartCsImeService : InputMethodService() {
    private enum class DrawerMode { QWERTY, FAQ, VOICE, TONE, EMOJI }
    private enum class ShiftState { OFF, ONCE, CAPS_LOCK }

    // Cohesive Material You Charcoal + OSEE Teal palette (zero competing rainbow blocks)
    private object Palette {
        const val BG_CANVAS = "#13151B"
        const val BG_SURFACE = "#1B1E27"
        const val BG_KEY = "#262A36"
        const val BG_KEY_PRESSED = "#383E50"
        const val BG_KEY_MOD = "#1E222D"
        const val BG_KEY_SHADOW = "#0A0C10"
        const val BORDER_HAIRLINE = "#282D3B"
        const val ACCENT_TEAL = "#0D9488"
        const val ACCENT_TEAL_PRESSED = "#0F766E"
        const val ACCENT_TEAL_SOFT = "#133A3A"
        const val ACCENT_TEAL_TEXT = "#5EEAD4"
        const val TEXT_PRIMARY = "#F1F5F9"
        const val TEXT_SECONDARY = "#94A3B8"
        const val WARN_AMBER_BG = "#33260E"
        const val WARN_AMBER_TEXT = "#FCD34D"
        const val DANGER_RED = "#DC2626"
    }

    private val csQuickEmojis = listOf(
        "🙏", "😊", "✅", "👍", "✨", "📌", "⏰", "💬",
        "📄", "🎉", "🔥", "💡", "📞", "💳", "🎓", "🤝",
    )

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
    private var shiftState: ShiftState = ShiftState.OFF
    private var lastShiftTapMs: Long = 0L
    private var symbolsMode: Boolean = false
    private var cachedFaqs: List<LocalFaq> = emptyList()
    private var activeSlashLen: Int = 0
    private val pendingBubbles = ArrayDeque<String>()

    // Jobs for hold-to-repeat backspace, live recording timer, and AI suggest requests
    private var backspaceJob: Job? = null
    private var recTimerJob: Job? = null
    private var suggestJob: Job? = null
    private var lastSuggestedSignature: String? = null
    private var suggestBannerActive: Boolean = false
    private var replaceDraftOnInsert: Boolean = false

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
            ChatContextStore.clearAll()
            cachedFaqs = emptyList()
            scope.launch {
                Toast.makeText(this@SmartCsImeService, "Sesi CS dicabut admin. Silakan login ulang.", Toast.LENGTH_LONG).show()
            }
        }
        audioManager = VoiceAudioManager(this)
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboardManager.addPrimaryClipChangedListener(clipListener)
        cachedFaqs = faqStore.getAllActive()
        ChatContextStore.onContextChanged = { snap ->
            scope.launch {
                if (!isInputViewShown || sensitiveLocked) return@launch
                val activePkg = currentEditor?.packageName
                if (activePkg != null && snap.packageName == activePkg) {
                    val curDraft = readCurrentInputText()
                    if (curDraft.length <= 2 && pendingBubbles.isEmpty()) {
                        fetchAiSuggestionsForSnapshot(snap, csDraft = null, force = false)
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        ChatContextStore.onContextChanged = null
        backspaceJob?.cancel()
        recTimerJob?.cancel()
        suggestJob?.cancel()
        clipboardManager.removePrimaryClipChangedListener(clipListener)
        audioManager.release()
        scope.cancel()
        super.onDestroy()
    }

    override fun onCreateInputView(): View {
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor(Palette.BG_CANVAS))
            setPadding(dp(4), 0, dp(4), dp(8))
        }

        // Subtle top 1dp hairline divider
        rootContainer.addView(View(this).apply {
            setBackgroundColor(Color.parseColor(Palette.BORDER_HAIRLINE))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1))
        })

        // Zona 1: Refined Action Toolbar (44dp)
        toolbarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(4), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(44))
        }
        rebuildToolbar()
        rootContainer.addView(toolbarRow)

        // Sensitive Field Lock Banner
        safeBanner = TextView(this).apply {
            text = "Mode Aman  •  AI & Clipboard Nonaktif"
            setTextColor(Color.parseColor(Palette.TEXT_SECONDARY))
            textSize = 11.5f
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor(Palette.BG_SURFACE))
            setPadding(dp(10), dp(9), dp(10), dp(9))
            visibility = View.GONE
        }
        rootContainer.addView(safeBanner)

        // Zona 2: Smart Candidate Strip & Queued Multi-Bubble Strip
        candidateStrip = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        rootContainer.addView(candidateStrip)

        // Long-Press Full Preview Sheet
        previewOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = borderedPill(Palette.BG_SURFACE, Palette.BORDER_HAIRLINE, 12f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { setMargins(dp(4), dp(4), dp(4), dp(6)) }
            visibility = View.GONE
        }
        previewText = TextView(this).apply {
            setTextColor(Color.parseColor(Palette.TEXT_PRIMARY))
            textSize = 13f
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        val previewActions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }
        previewActions.addView(makeCompactButton("Tutup", Palette.BG_KEY_MOD, Color.parseColor(Palette.TEXT_PRIMARY)) {
            previewOverlay.visibility = View.GONE
        })
        previewOverlay.addView(previewText)
        previewOverlay.addView(previewActions)
        rootContainer.addView(previewOverlay)

        // Zona 3: QWERTY or Switchable Drawer
        zone3Host = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        qwertyContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        drawerContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(4), dp(4), dp(4), dp(2))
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
            suggestJob?.cancel()
            suggestBannerActive = false
            toolbarRow.visibility = View.GONE
            candidateStrip.visibility = View.GONE
            safeBanner.visibility = View.VISIBLE
            switchDrawer(DrawerMode.QWERTY)
            applyAutoCapitalization()
            return
        }

        safeBanner.visibility = View.GONE
        toolbarRow.visibility = View.VISIBLE
        rebuildToolbar()
        cachedFaqs = faqStore.getAllActive()
        applyAutoCapitalization()
        if (pendingBubbles.isNotEmpty()) {
            renderPendingBubbleBanner()
        }
        backgroundDeltaSync()
        triggerSmartChatSuggest(manual = false)
    }

    private fun rebuildToolbar() {
        if (!::toolbarRow.isInitialized) return
        toolbarRow.removeAllViews()
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        // Subtle unified pill buttons — only the active drawer or active AI Suggest glows soft teal
        strip.addView(makeToolbarPill("✦ Suggest", active = suggestBannerActive) {
            tapHaptic(it)
            triggerSmartChatSuggest(manual = true)
        })
        strip.addView(makePersonaToolbarPill(active = drawerMode == DrawerMode.VOICE) {
            tapHaptic(it)
            toggleDrawer(DrawerMode.VOICE)
        })
        strip.addView(makeToolbarPill("FAQ", active = drawerMode == DrawerMode.FAQ) {
            tapHaptic(it)
            toggleDrawer(DrawerMode.FAQ)
        })
        strip.addView(makeToolbarPill("Nada", active = drawerMode == DrawerMode.TONE) {
            tapHaptic(it)
            toggleDrawer(DrawerMode.TONE)
        })
        strip.addView(makeToolbarPill("😊", active = drawerMode == DrawerMode.EMOJI) {
            tapHaptic(it)
            toggleDrawer(DrawerMode.EMOJI)
        })

        scroll.addView(strip)
        toolbarRow.addView(scroll)

        // Quiet 1-Tap Globe Switch Button back to Gboard / default keyboard
        val globeBtn = makeToolbarPill("🌐", active = false) {
            tapHaptic(it)
            switchBackToDefaultKeyboard()
        }
        toolbarRow.addView(globeBtn)
    }

    private fun makeToolbarPill(label: String, active: Boolean, onClick: (View) -> Unit): TextView {
        val bg = if (active) {
            borderedPill(Palette.ACCENT_TEAL_SOFT, Palette.ACCENT_TEAL, 16f)
        } else {
            borderedPill(Palette.BG_SURFACE, Palette.BORDER_HAIRLINE, 16f)
        }
        val fg = if (active) Palette.ACCENT_TEAL_TEXT else Palette.TEXT_PRIMARY
        return TextView(this).apply {
            text = label
            setTextColor(Color.parseColor(fg))
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            background = bg
            setPadding(dp(11), dp(5), dp(11), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(32),
            ).apply {
                leftMargin = dp(2)
                rightMargin = dp(3)
            }
            setOnClickListener(onClick)
        }
    }

    private fun makePersonaToolbarPill(active: Boolean, onClick: (View) -> Unit): LinearLayout {
        val bg = if (active) {
            borderedPill(Palette.ACCENT_TEAL_SOFT, Palette.ACCENT_TEAL, 16f)
        } else {
            borderedPill(Palette.BG_SURFACE, Palette.BORDER_HAIRLINE, 16f)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = bg
            setPadding(dp(9), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(32),
            ).apply {
                leftMargin = dp(2)
                rightMargin = dp(3)
            }
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(runCatching { Color.parseColor(activePersonaColor()) }.getOrDefault(Color.parseColor("#EC4899")))
                }
                layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply { rightMargin = dp(6) }
            })
            addView(TextView(context).apply {
                text = activePersonaLabel()
                setTextColor(Color.parseColor(if (active) Palette.ACCENT_TEAL_TEXT else Palette.TEXT_PRIMARY))
                textSize = 12f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            })
            setOnClickListener(onClick)
        }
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
        if (drawerMode == target) switchDrawer(DrawerMode.QWERTY) else switchDrawer(target)
    }

    private fun switchDrawer(mode: DrawerMode) {
        drawerMode = mode
        rebuildToolbar()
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
            DrawerMode.EMOJI -> renderEmojiDrawer()
            DrawerMode.QWERTY -> Unit
        }
    }

    // === Zona 2: Auto-Read Chat AI Suggests, Clipboard Fallback, Offline Slash & Multi-Bubble ===
    private fun triggerSmartChatSuggest(manual: Boolean) {
        if (sensitiveLocked) return
        val allowed = prefs.getAllowedPackages()
        if (!SensitiveFieldGuard.isAiAndClipboardAllowed(currentEditor, allowed)) {
            if (manual) showStatusStrip("AI Suggest hanya aktif di WhatsApp, AnyChat, IG, Telegram, Messenger.")
            return
        }

        val activePkg = currentEditor?.packageName
        val curDraft = readCurrentInputText()
        // Trigger a fresh on-demand Accessibility read of the active chat screen if enabled
        ChatScreenReaderService.triggerLiveScan(activePkg)
        val liveSnap = ChatContextStore.getFreshContext(activePkg)

        if (liveSnap != null) {
            val draftHint = if (manual && curDraft.length in 2..200) curDraft else null
            fetchAiSuggestionsForSnapshot(liveSnap, csDraft = draftHint, force = manual)
            return
        }

        if (manual && curDraft.length in 2..200) {
            val draftSnap = ChatContextSnapshot(
                packageName = activePkg ?: "id.osee.smartcsime",
                source = "draft",
                senderName = null,
                messages = listOf(ChatMessageItem("customer", curDraft)),
                timestampMs = System.currentTimeMillis(),
            )
            fetchAiSuggestionsForSnapshot(draftSnap, csDraft = curDraft, force = true)
            return
        }

        maybeTriggerClipboardRecall(manual = manual)
    }

    private fun fetchAiSuggestionsForSnapshot(
        snap: ChatContextSnapshot,
        csDraft: String?,
        force: Boolean,
    ) {
        if (sensitiveLocked) return
        val sig = "${snap.signature()}|draft=${csDraft.orEmpty()}"
        if (!force && sig == lastSuggestedSignature && candidateStrip.visibility == View.VISIBLE) {
            return
        }
        lastSuggestedSignature = sig
        replaceDraftOnInsert = !csDraft.isNullOrBlank()

        val previewMsg = (csDraft?.takeIf { it.isNotBlank() } ?: snap.latestCustomerMessage().orEmpty())
            .replace(Regex("""\s+"""), " ")
            .trim()
        val shortPreview = if (previewMsg.length > 52) previewMsg.take(51) + "…" else previewMsg
        val sourceTag = when (snap.source) {
            "accessibility" -> "Auto-Baca"
            "notification" -> "Notif"
            "sandbox" -> "Simulasi"
            "draft" -> "Draf CS"
            else -> "Clipboard"
        }

        if (!prefs.isLoggedIn()) {
            val offline = SmartSuggestMatcher.buildOfflineSuggestions(cachedFaqs, previewMsg)
            renderAiSuggestionCards(
                contextSnippet = shortPreview,
                sourceTag = "$sourceTag • Offline",
                handoverFlag = false,
                suggestions = offline.map { SuggestedReplyDto(it.style, it.label, it.text, it.faqId) },
            )
            return
        }

        showStatusStrip("✦ AI membaca chat ($sourceTag): \"$shortPreview\"...")
        suggestJob?.cancel()
        suggestJob = scope.launch {
            val turns = snap.messages.takeLast(6).map { ChatTurnDto(it.role, it.text) }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    api.suggestReplies(
                        messages = turns,
                        csDraft = csDraft,
                        source = if (snap.source == "sandbox") "manual" else snap.source,
                        maxSuggestions = 3,
                    )
                }
            }
            result.onSuccess { resp ->
                if (resp.suggestions.isEmpty()) {
                    showStatusStrip("Belum ada saran AI cocok.")
                } else {
                    val providerTag = if (resp.provider == "deterministic") sourceTag else "$sourceTag • AI"
                    renderAiSuggestionCards(
                        contextSnippet = shortPreview,
                        sourceTag = providerTag,
                        handoverFlag = resp.handoverFlag,
                        suggestions = resp.suggestions,
                    )
                }
            }.onFailure { err ->
                if (err is TokenRevokedException) {
                    showStatusStrip("Akses dicabut admin. Login ulang di aplikasi OSEE.")
                } else {
                    val offline = SmartSuggestMatcher.buildOfflineSuggestions(cachedFaqs, previewMsg)
                    renderAiSuggestionCards(
                        contextSnippet = shortPreview,
                        sourceTag = "$sourceTag • Offline",
                        handoverFlag = false,
                        suggestions = offline.map { SuggestedReplyDto(it.style, it.label, it.text, it.faqId) },
                    )
                }
            }
        }
    }

    private fun renderAiSuggestionCards(
        contextSnippet: String,
        sourceTag: String,
        handoverFlag: Boolean,
        suggestions: List<SuggestedReplyDto>,
    ) {
        candidateStrip.removeAllViews()
        candidateStrip.visibility = View.VISIBLE
        suggestBannerActive = true
        rebuildToolbar()

        // Compact 1-line live context bar so CS sees what AI read + 1-tap refresh
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(2), dp(5))
        }
        val headerLabel = buildString {
            append("💬 ")
            if (handoverFlag) append("⚠️ Eskalasi • ")
            append(sourceTag)
            if (contextSnippet.isNotBlank()) append(": \"$contextSnippet\"")
        }
        header.addView(TextView(this).apply {
            text = headerLabel
            setTextColor(Color.parseColor(if (handoverFlag) Palette.WARN_AMBER_TEXT else Palette.TEXT_SECONDARY))
            textSize = 11f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(makeCompactButton("↻", Palette.BG_KEY_MOD, Color.parseColor(Palette.ACCENT_TEAL_TEXT)) {
            triggerSmartChatSuggest(manual = true)
        })
        header.addView(makeCompactButton("✕", Palette.BG_KEY_MOD, Color.parseColor(Palette.TEXT_SECONDARY)) {
            candidateStrip.visibility = View.GONE
            suggestBannerActive = false
            rebuildToolbar()
        })
        candidateStrip.addView(header)

        suggestions.forEachIndexed { idx, item ->
            val resolvedAnswer = SlashMatcher.resolveVariables(
                item.text,
                prefs.userName,
                Calendar.getInstance().get(Calendar.HOUR_OF_DAY),
            )
            val cardBg = if (idx == 0) {
                borderedPill(
                    if (handoverFlag) Palette.WARN_AMBER_BG else Palette.ACCENT_TEAL_SOFT,
                    if (handoverFlag) Palette.WARN_AMBER_TEXT else Palette.ACCENT_TEAL,
                    10f,
                )
            } else {
                borderedPill(Palette.BG_SURFACE, Palette.BORDER_HAIRLINE, 10f)
            }
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardBg
                setPadding(dp(10), dp(7), dp(6), dp(7))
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
                text = item.label
                setTextColor(Color.parseColor(if (handoverFlag && idx == 0) Palette.WARN_AMBER_TEXT else Palette.ACCENT_TEAL_TEXT))
                textSize = 10.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
            })
            textCol.addView(TextView(this).apply {
                text = resolvedAnswer
                setTextColor(Color.parseColor(Palette.TEXT_PRIMARY))
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            textCol.setOnLongClickListener {
                previewText.text = resolvedAnswer
                previewOverlay.visibility = View.VISIBLE
                true
            }
            textCol.setOnClickListener { insertSuggestedReply(resolvedAnswer) }

            card.addView(textCol)
            card.addView(makeCompactButton("Sisip", Palette.ACCENT_TEAL, Color.WHITE) {
                insertSuggestedReply(resolvedAnswer)
            })
            if (BubbleSplitter.split(resolvedAnswer).size > 1) {
                card.addView(makeCompactButton("Pecah", Palette.BG_KEY_MOD, Color.parseColor(Palette.TEXT_PRIMARY)) {
                    insertSplitBubbles(resolvedAnswer)
                })
            }
            card.addView(makeCompactButton("VN", Palette.BG_KEY_MOD, Color.parseColor(Palette.ACCENT_TEAL_TEXT)) {
                switchDrawer(DrawerMode.VOICE)
                triggerTextToVoiceNote(resolvedAnswer, item.faqId)
            })
            candidateStrip.addView(card)
        }
    }

    private fun insertSuggestedReply(text: String) {
        val ic = currentInputConnection ?: return
        if (replaceDraftOnInsert) {
            replaceCurrentInputText(text)
            replaceDraftOnInsert = false
            activeSlashLen = 0
        } else if (activeSlashLen > 0) {
            ic.deleteSurroundingText(activeSlashLen, 0)
            activeSlashLen = 0
            ic.commitText(text, 1)
        } else {
            ic.commitText(text, 1)
        }
        candidateStrip.visibility = View.GONE
        suggestBannerActive = false
        rebuildToolbar()
        switchDrawer(DrawerMode.QWERTY)
    }

    private fun maybeTriggerClipboardRecall(manual: Boolean) {
        if (sensitiveLocked) return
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
            showStatusStrip("AI Suggest hanya aktif di WhatsApp, AnyChat, IG, Telegram, Messenger.")
            return
        }

        val clipText = clipboardManager.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
        if (clipText.length < 3) {
            if (manual) showStatusStrip("Aktifkan Auto-Baca Chat di aplikasi OSEE, atau copy chat customer lalu tekan ✦ Suggest.")
            return
        }
        clipboardGate.markConsumed(ts)
        val clipSnap = ChatContextSnapshot(
            packageName = currentEditor?.packageName ?: "clipboard",
            source = "clipboard",
            senderName = null,
            messages = listOf(ChatMessageItem("customer", clipText)),
            timestampMs = System.currentTimeMillis(),
        )
        fetchAiSuggestionsForSnapshot(clipSnap, csDraft = null, force = true)
    }

    private fun checkOfflineSlashTrigger() {
        if (sensitiveLocked) return
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(56, 0)?.toString().orEmpty()
        val token = SlashMatcher.extractTrailingSlashToken(before)
        if (token != null) {
            activeSlashLen = token.length
            replaceDraftOnInsert = false
            val matches = SlashMatcher.searchOffline(cachedFaqs, token, limit = 3)
            if (matches.isEmpty()) {
                candidateStrip.visibility = View.GONE
                return
            }
            renderCandidateCards(
                matches.map { Triple(it.title, it.answerText, "${it.shortcut}  Offline") },
                faqIds = matches.map { it.id },
            )
            return
        }

        if (activeSlashLen > 0) {
            activeSlashLen = 0
            if (pendingBubbles.isEmpty()) candidateStrip.visibility = View.GONE
        }

        // Zero-slash instant predictive CS replies while typing normal words
        val trimmed = before.trim()
        if (trimmed.length in 3..55 && pendingBubbles.isEmpty()) {
            val quickMatches = SmartSuggestMatcher.suggestWhileTyping(cachedFaqs, trimmed, limit = 2)
            if (quickMatches.isNotEmpty()) {
                replaceDraftOnInsert = true
                renderAiSuggestionCards(
                    contextSnippet = trimmed,
                    sourceTag = "Cepat",
                    handoverFlag = false,
                    suggestions = quickMatches.map { SuggestedReplyDto(it.style, it.label, it.text, it.faqId) },
                )
            }
        }
    }

    private fun showStatusStrip(msg: String) {
        candidateStrip.removeAllViews()
        candidateStrip.visibility = View.VISIBLE
        candidateStrip.addView(TextView(this).apply {
            text = msg
            setTextColor(Color.parseColor(Palette.TEXT_SECONDARY))
            textSize = 11.5f
            setPadding(dp(8), dp(6), dp(8), dp(6))
        })
    }

    private fun renderPendingBubbleBanner() {
        val nextBubble = pendingBubbles.firstOrNull() ?: run {
            candidateStrip.visibility = View.GONE
            return
        }
        candidateStrip.removeAllViews()
        candidateStrip.visibility = View.VISIBLE
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = borderedPill(Palette.ACCENT_TEAL_SOFT, Palette.ACCENT_TEAL, 10f)
            setPadding(dp(10), dp(7), dp(8), dp(7))
        }
        card.addView(TextView(this).apply {
            text = "Bubble berikutnya (${pendingBubbles.size} tersisa): $nextBubble"
            setTextColor(Color.parseColor(Palette.TEXT_PRIMARY))
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        card.addView(makeCompactButton("Sisip", Palette.ACCENT_TEAL, Color.WHITE) {
            val b = pendingBubbles.removeFirstOrNull() ?: return@makeCompactButton
            currentInputConnection?.commitText(b, 1)
            renderPendingBubbleBanner()
        })
        card.addView(makeCompactButton("✕", Palette.BG_KEY_MOD, Color.parseColor(Palette.TEXT_SECONDARY)) {
            pendingBubbles.clear()
            candidateStrip.visibility = View.GONE
        })
        candidateStrip.addView(card)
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
                background = borderedPill(Palette.BG_SURFACE, Palette.BORDER_HAIRLINE, 10f)
                setPadding(dp(10), dp(7), dp(6), dp(7))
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
                text = "$badge  •  $title"
                setTextColor(Color.parseColor(Palette.ACCENT_TEAL_TEXT))
                textSize = 11f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            textCol.addView(TextView(this).apply {
                text = resolvedAnswer
                setTextColor(Color.parseColor(Palette.TEXT_PRIMARY))
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            textCol.setOnLongClickListener {
                previewText.text = resolvedAnswer
                previewOverlay.visibility = View.VISIBLE
                true
            }
            textCol.setOnClickListener { insertTextReplacingSlash(resolvedAnswer) }

            card.addView(textCol)
            card.addView(makeCompactButton("Sisip", Palette.ACCENT_TEAL, Color.WHITE) {
                insertTextReplacingSlash(resolvedAnswer)
            })
            if (BubbleSplitter.split(resolvedAnswer).size > 1) {
                card.addView(makeCompactButton("Pecah", Palette.BG_KEY_MOD, Color.parseColor(Palette.TEXT_PRIMARY)) {
                    insertSplitBubbles(resolvedAnswer)
                })
            }
            card.addView(makeCompactButton("VN", Palette.BG_KEY_MOD, Color.parseColor(Palette.ACCENT_TEAL_TEXT)) {
                switchDrawer(DrawerMode.VOICE)
                triggerTextToVoiceNote(resolvedAnswer, faqIds.getOrNull(idx))
            })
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

    private fun insertSplitBubbles(fullText: String) {
        val parts = BubbleSplitter.split(fullText, maxBubbles = 3)
        if (parts.isEmpty()) return
        val ic = currentInputConnection ?: return
        if (replaceDraftOnInsert) {
            replaceCurrentInputText(parts.first())
            replaceDraftOnInsert = false
            activeSlashLen = 0
        } else {
            if (activeSlashLen > 0) {
                ic.deleteSurroundingText(activeSlashLen, 0)
                activeSlashLen = 0
            }
            ic.commitText(parts.first(), 1)
        }
        pendingBubbles.clear()
        if (parts.size > 1) {
            parts.drop(1).forEach { pendingBubbles.addLast(it) }
            renderPendingBubbleBanner()
        } else {
            candidateStrip.visibility = View.GONE
        }
        suggestBannerActive = false
        rebuildToolbar()
        switchDrawer(DrawerMode.QWERTY)
    }

    // === Zona 3 Drawer A: Offline FAQ Browser + Quick Filter Chips ===
    private fun renderFaqDrawer(categoryFilter: String = "semua", keywordFilter: String = "") {
        drawerContainer.removeAllViews()
        val cats = listOf("semua", "pendaftaran", "jadwal", "pembayaran", "teknis", "komplain")
        val chipRow = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val inner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (cat in cats) {
            val active = cat == categoryFilter && keywordFilter.isBlank()
            inner.addView(makeToolbarPill(cat.replaceFirstChar { it.uppercase() }, active) {
                renderFaqDrawer(cat, "")
            })
        }
        inner.addView(makeToolbarPill("QWERTY", false) { switchDrawer(DrawerMode.QWERTY) })
        chipRow.addView(inner)
        drawerContainer.addView(chipRow)

        // Quick topic chips for instant 1-tap offline lookup
        val quickTopics = listOf("biaya", "jadwal", "daftar", "zoom", "login", "sertifikat", "refund")
        val topicScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, dp(4), 0, dp(4))
        }
        val topicRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (kw in quickTopics) {
            val active = keywordFilter.equals(kw, true)
            topicRow.addView(makeCompactButton(
                "#$kw",
                if (active) Palette.ACCENT_TEAL_SOFT else Palette.BG_KEY_MOD,
                Color.parseColor(if (active) Palette.ACCENT_TEAL_TEXT else Palette.TEXT_SECONDARY),
            ) {
                renderFaqDrawer("semua", if (active) "" else kw)
            })
        }
        topicScroll.addView(topicRow)
        drawerContainer.addView(topicScroll)

        val listScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(196))
        }
        val listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val items = if (keywordFilter.isNotBlank()) {
            SlashMatcher.searchOffline(cachedFaqs, keywordFilter, limit = 15)
        } else {
            cachedFaqs.filter { categoryFilter == "semua" || it.category.equals(categoryFilter, true) }
        }

        if (items.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = "Belum ada FAQ cocok. Buka aplikasi OSEE Smart CS → Sync FAQ."
                setTextColor(Color.parseColor(Palette.TEXT_SECONDARY))
                textSize = 12f
                setPadding(dp(8), dp(14), dp(8), dp(14))
            })
        } else {
            for (faq in items) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = borderedPill(Palette.BG_SURFACE, Palette.BORDER_HAIRLINE, 10f)
                    setPadding(dp(10), dp(7), dp(6), dp(7))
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
                    text = "${faq.shortcut}  •  ${faq.title}"
                    setTextColor(Color.parseColor(Palette.ACCENT_TEAL_TEXT))
                    textSize = 11.5f
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                })
                col.addView(TextView(this).apply {
                    text = faq.answerText
                    setTextColor(Color.parseColor(Palette.TEXT_PRIMARY))
                    textSize = 11.5f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
                row.addView(col)
                row.addView(makeCompactButton("Sisip", Palette.ACCENT_TEAL, Color.WHITE) {
                    insertTextReplacingSlash(faq.answerText)
                })
                row.addView(makeCompactButton("VN", Palette.BG_KEY_MOD, Color.parseColor(Palette.ACCENT_TEAL_TEXT)) {
                    switchDrawer(DrawerMode.VOICE)
                    triggerTextToVoiceNote(faq.answerText, faq.id)
                })
                listBox.addView(row)
            }
        }
        listScroll.addView(listBox)
        drawerContainer.addView(listScroll)
    }

    // === Zona 3 Drawer B: Voice Note Persona Studio ===
    private fun renderVoiceDrawer(statusMessage: String = "Tahan tombol rekam untuk bicara atau ubah teks chat jadi VN.") {
        drawerContainer.removeAllViews()
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(232))
        }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Persona selector with clean color dots
        val personas = prefs.getPersonas()
        val pRow = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val pInner = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (p in personas) {
            val selected = p.id == prefs.activePersonaId
            pInner.addView(makeToolbarPill("● ${p.label}", active = selected) {
                prefs.activePersonaId = p.id
                rebuildToolbar()
                renderVoiceDrawer("Persona aktif: ${p.label}")
            })
        }
        pInner.addView(makeToolbarPill("QWERTY", false) { switchDrawer(DrawerMode.QWERTY) })
        pRow.addView(pInner)
        box.addView(pRow)

        val statusTv = TextView(this).apply {
            text = statusMessage
            setTextColor(Color.parseColor(Palette.TEXT_SECONDARY))
            textSize = 12f
            setPadding(dp(4), dp(8), dp(4), dp(8))
        }
        box.addView(statusTv)

        val recRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val micBtn = TextView(this).apply {
            text = "🎙  Tahan & Bicara  →  ${activePersonaLabel()}"
            setTextColor(Color.WHITE)
            textSize = 12.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            background = keycapDrawable(Palette.ACCENT_TEAL, Palette.DANGER_RED, 12f)
            layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply { rightMargin = dp(6) }
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.isPressed = true
                        tapHaptic(v)
                        startVoiceRecording(statusTv, this)
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.isPressed = false
                        finishVoiceRecordingAndConvert(statusTv, this)
                        true
                    }
                    else -> false
                }
            }
        }
        val draftToVnBtn = makeCompactButton("Teks → VN", Palette.BG_KEY_MOD, Color.parseColor(Palette.TEXT_PRIMARY)) {
            val draft = readCurrentInputText()
            if (draft.isBlank()) {
                statusTv.text = "Kotak ketik kosong. Ketik teks dulu atau tekan VN di FAQ."
            } else {
                triggerTextToVoiceNote(draft, null)
            }
        }
        recRow.addView(micBtn)
        recRow.addView(draftToVnBtn)
        box.addView(recRow)

        val meta = lastTtsMeta
        val ogg = lastOggFile
        if (meta != null && ogg != null && ogg.exists()) {
            val previewBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = borderedPill(Palette.BG_SURFACE, Palette.BORDER_HAIRLINE, 12f)
                setPadding(dp(10), dp(9), dp(10), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) }
            }
            previewBox.addView(TextView(this).apply {
                text = "Siap (${String.format("%.1f", meta.durationMs / 1000.0)}s • ${meta.provider}): ${meta.cleanedTranscript ?: meta.normalizedText}"
                setTextColor(Color.parseColor(Palette.TEXT_PRIMARY))
                textSize = 11.5f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            val controls = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, 0)
            }
            lateinit var playBtn: TextView
            playBtn = makeCompactButton("▶ Putar", Palette.BG_KEY_MOD, Color.parseColor(Palette.TEXT_PRIMARY)) {
                audioManager.togglePreview(ogg) { playing ->
                    playBtn.text = if (playing) "■ Stop" else "▶ Putar"
                }
            }
            val directAnyChatBtn = makeCompactButton("Kirim AnyChat", Palette.ACCENT_TEAL, Color.WHITE) {
                loadAndShowAnyChatRecipients(box, meta.audioId, statusTv)
            }
            val shareFallbackBtn = makeCompactButton("Share WA/App", Palette.BG_KEY_MOD, Color.parseColor(Palette.ACCENT_TEAL_TEXT)) {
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

    private fun startVoiceRecording(statusTv: TextView, micBtn: TextView) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            statusTv.text = "Izin Mic belum aktif. Buka aplikasi OSEE Smart CS → Izinkan Mikrofon."
            return
        }
        runCatching {
            audioManager.startRecording()
            isRecording = true
            micBtn.background = borderedPill(Palette.DANGER_RED, Palette.DANGER_RED, 12f)
            recTimerJob?.cancel()
            recTimerJob = scope.launch {
                var secs = 0
                while (isActive && isRecording) {
                    val mm = secs / 60
                    val ss = secs % 60
                    micBtn.text = "● Merekam %02d:%02d — Lepas untuk konversi".format(mm, ss)
                    statusTv.text = "Sedang merekam suara agen..."
                    delay(1000)
                    secs++
                }
            }
        }.onFailure {
            isRecording = false
            statusTv.text = "Gagal mulai rekam mic: ${it.message}"
        }
    }

    private fun finishVoiceRecordingAndConvert(statusTv: TextView, micBtn: TextView) {
        if (!isRecording) return
        isRecording = false
        recTimerJob?.cancel()
        micBtn.background = keycapDrawable(Palette.ACCENT_TEAL, Palette.DANGER_RED, 12f)
        micBtn.text = "🎙  Tahan & Bicara  →  ${activePersonaLabel()}"

        val recFile = audioManager.stopRecording()
        if (recFile == null) {
            statusTv.text = "Rekaman terlalu pendek. Tahan tombol minimal 1 detik."
            return
        }
        statusTv.text = "Mengonversi suara ke ${activePersonaLabel()} (OGG Opus)..."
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
                renderVoiceDrawer("Voice Note siap (${dto.latencyMs} ms). Putar dulu sebelum kirim.")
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
                renderVoiceDrawer("Voice Note siap ($cacheTag). Tekan Putar atau Kirim.")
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
                    container.addView(makeConversationRow(c) { sendDirectVoice(audioId, c, statusTv) })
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
            background = borderedPill(Palette.BG_SURFACE, Palette.BORDER_HAIRLINE, 10f)
            setPadding(dp(10), dp(7), dp(6), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(4) }
            addView(TextView(context).apply {
                text = "${c.contactName} (${c.phoneMasked}) — ${c.lastSnippet}"
                setTextColor(Color.parseColor(Palette.TEXT_PRIMARY))
                textSize = 11.5f
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            addView(makeCompactButton("Kirim", Palette.ACCENT_TEAL, Color.WHITE, onClick))
        }
    }

    private fun sendDirectVoice(audioId: String, conv: ActiveConversationDto, statusTv: TextView) {
        statusTv.text = "Mengirim native Voice Note ke ${conv.contactName}..."
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { api.sendVoiceDirect(audioId, conv.externalConvId) } }
            res.onSuccess {
                renderVoiceDrawer("Terkirim ke ${conv.contactName} (${it.status}).")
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
            setTextColor(Color.parseColor(Palette.TEXT_SECONDARY))
            textSize = 12f
            setPadding(dp(6), dp(6), dp(6), dp(10))
        }
        drawerContainer.addView(statusTv)

        val tones = listOf(
            "ramah_hangat" to "Ramah & Hangat",
            "santai_wa" to "Santai WA",
            "formal" to "Formal",
            "singkat" to "Singkat",
        )
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((code, label) in tones) {
            row.addView(makeToolbarPill(label, active = false) {
                val cur = readCurrentInputText()
                if (cur.isBlank()) {
                    statusTv.text = "Kotak ketik masih kosong."
                    return@makeToolbarPill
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
        drawerContainer.addView(row)
    }

    // === Zona 3 Drawer D: Warm CS Emoji Picker ===
    private fun renderEmojiDrawer() {
        drawerContainer.removeAllViews()
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(2), dp(4), dp(6))
        }
        header.addView(TextView(this).apply {
            text = "Emoji Cepat CS Indonesia"
            setTextColor(Color.parseColor(Palette.TEXT_SECONDARY))
            textSize = 11.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(makeToolbarPill("QWERTY", false) { switchDrawer(DrawerMode.QWERTY) })
        drawerContainer.addView(header)

        for (chunk in csQuickEmojis.chunked(8)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply {
                    bottomMargin = dp(4)
                }
            }
            for (emoji in chunk) {
                row.addView(TextView(this).apply {
                    text = emoji
                    textSize = 22f
                    gravity = Gravity.CENTER
                    background = keycapDrawable(Palette.BG_KEY, Palette.BG_KEY_PRESSED, 8f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                        setMargins(dp(2), 0, dp(2), 0)
                    }
                    setOnClickListener {
                        tapHaptic(it)
                        currentInputConnection?.commitText(emoji, 1)
                    }
                })
            }
            drawerContainer.addView(row)
        }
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

    private fun applyAutoCapitalization() {
        if (symbolsMode || shiftState == ShiftState.CAPS_LOCK) return
        val before = currentInputConnection?.getTextBeforeCursor(24, 0)?.toString().orEmpty()
        val wantUpper = AutoCapHelper.shouldAutoCapitalize(before)
        val next = if (wantUpper) ShiftState.ONCE else ShiftState.OFF
        if (next != shiftState) {
            shiftState = next
            rebuildQwertyKeys()
        }
    }

    // === Zona 3 Default: Flagship Gboard-Style Staggered QWERTY with 3D Tactile Keycaps ===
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
                listOf("ABC", "🙏", ",", "SPACE", ".", "ENTER"),
            )
        }

        val isUpper = shiftState != ShiftState.OFF
        rows.forEachIndexed { rowIdx, keys ->
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                // True Gboard staggered indentation on Row 2 (ASDFGHJKL)
                val sideIndent = if (!symbolsMode && rowIdx == 1) dp(18) else dp(1)
                setPadding(sideIndent, 0, sideIndent, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(48),
                ).apply { topMargin = dp(5) }
            }

            for (k in keys) {
                val weight = when (k) {
                    "SPACE" -> 3.8f
                    "SHIFT", "DEL", "123", "ABC", "ENTER" -> 1.45f
                    else -> 1f
                }
                val label = when (k) {
                    "SHIFT" -> when (shiftState) {
                        ShiftState.OFF -> "⇧"
                        ShiftState.ONCE -> "⇧"
                        ShiftState.CAPS_LOCK -> "⇪"
                    }
                    "DEL" -> "⌫"
                    "SPACE" -> "Bahasa Indonesia"
                    "ENTER" -> "↵"
                    else -> if (!symbolsMode && isUpper && k.length == 1) k.uppercase() else k
                }
                val (bgNormal, bgPressed, textColorHex) = when (k) {
                    "ENTER" -> Triple(Palette.ACCENT_TEAL, Palette.ACCENT_TEAL_PRESSED, "#FFFFFF")
                    "SHIFT" -> when (shiftState) {
                        ShiftState.OFF -> Triple(Palette.BG_KEY_MOD, Palette.BG_KEY_PRESSED, Palette.TEXT_PRIMARY)
                        ShiftState.ONCE -> Triple(Palette.ACCENT_TEAL_SOFT, Palette.ACCENT_TEAL, Palette.ACCENT_TEAL_TEXT)
                        ShiftState.CAPS_LOCK -> Triple(Palette.ACCENT_TEAL, Palette.ACCENT_TEAL_PRESSED, "#FFFFFF")
                    }
                    "DEL", "123", "ABC", ",", "." -> Triple(Palette.BG_KEY_MOD, Palette.BG_KEY_PRESSED, Palette.TEXT_PRIMARY)
                    "/" -> Triple(Palette.BG_KEY_MOD, Palette.BG_KEY_PRESSED, Palette.ACCENT_TEAL_TEXT)
                    "SPACE" -> Triple(Palette.BG_KEY, Palette.BG_KEY_PRESSED, Palette.TEXT_SECONDARY)
                    else -> Triple(Palette.BG_KEY, Palette.BG_KEY_PRESSED, Palette.TEXT_PRIMARY)
                }

                val keyBtn = TextView(this).apply {
                    text = label
                    setTextColor(Color.parseColor(textColorHex))
                    textSize = when (k) {
                        "SPACE" -> 12f
                        "123", "ABC" -> 13f
                        "SHIFT", "DEL", "ENTER" -> 20f
                        else -> 17f
                    }
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    gravity = Gravity.CENTER
                    background = keycapDrawable(bgNormal, bgPressed, 7f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                        leftMargin = dp(2)
                        rightMargin = dp(2)
                    }
                    if (k == "DEL") {
                        setOnTouchListener { v, event -> handleBackspaceTouch(v, event) }
                    } else {
                        setOnClickListener {
                            tapHaptic(it)
                            handleKeyTap(k)
                        }
                    }
                }
                rowLayout.addView(keyBtn)
            }
            qwertyContainer.addView(rowLayout)
        }
    }

    private fun handleBackspaceTouch(v: View, event: MotionEvent): Boolean {
        return when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                v.isPressed = true
                tapHaptic(v)
                deleteSingleChar()
                backspaceJob?.cancel()
                backspaceJob = scope.launch {
                    delay(380L)
                    while (isActive) {
                        deleteSingleChar()
                        delay(55L)
                    }
                }
                true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                v.isPressed = false
                backspaceJob?.cancel()
                applyAutoCapitalization()
                true
            }
            else -> false
        }
    }

    private fun deleteSingleChar() {
        currentInputConnection?.deleteSurroundingText(1, 0)
        checkOfflineSlashTrigger()
    }

    private fun handleKeyTap(key: String) {
        val ic = currentInputConnection ?: return
        when (key) {
            "SHIFT" -> {
                val now = System.currentTimeMillis()
                shiftState = when {
                    shiftState == ShiftState.ONCE && (now - lastShiftTapMs) < 350L -> ShiftState.CAPS_LOCK
                    shiftState == ShiftState.OFF -> ShiftState.ONCE
                    else -> ShiftState.OFF
                }
                lastShiftTapMs = now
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
            "SPACE" -> {
                ic.commitText(" ", 1)
                activeSlashLen = 0
                checkOfflineSlashTrigger()
                applyAutoCapitalization()
            }
            "ENTER" -> {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
                applyAutoCapitalization()
            }
            else -> {
                val out = if (!symbolsMode && shiftState != ShiftState.OFF && key.length == 1) key.uppercase() else key
                ic.commitText(out, 1)
                if (shiftState == ShiftState.ONCE) {
                    shiftState = ShiftState.OFF
                    rebuildQwertyKeys()
                }
                checkOfflineSlashTrigger()
            }
        }
    }

    // === Tactile 3D Drawable & UI Helpers ===
    private fun keycapDrawable(normalHex: String, pressedHex: String, radiusDp: Float): Drawable {
        val r = dp(radiusDp.toInt()).toFloat()
        val shadow = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(Color.parseColor(Palette.BG_KEY_SHADOW))
        }
        val faceNormal = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(Color.parseColor(normalHex))
        }
        val normalLayer = LayerDrawable(arrayOf(shadow, faceNormal)).apply {
            setLayerInset(1, 0, 0, 0, dp(2))
        }
        val facePressed = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(Color.parseColor(pressedHex))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), facePressed)
            addState(intArrayOf(), normalLayer)
        }
    }

    private fun borderedPill(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp.toInt()).toFloat()
            setColor(Color.parseColor(fillHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
        }
    }

    private fun makeCompactButton(label: String, bgHex: String, textColor: Int, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(textColor)
            textSize = 11f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            background = borderedPill(bgHex, Palette.BORDER_HAIRLINE, 8f)
            setPadding(dp(9), dp(6), dp(9), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(4) }
            setOnClickListener {
                tapHaptic(it)
                onClick()
            }
        }
    }

    private fun tapHaptic(v: View) {
        v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
