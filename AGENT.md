# AGENT.md — Engineering Handoff & Collaboration Guide

> **Repository:** `rein3400/smart-cs-keyboard` (Public)
> **Project:** OSEE Smart CS AI Keyboard — Android IME (`v1.2.0`) + Auto-Read Chat AI Suggests + FastAPI/pgvector Backend + Indonesian Voice Note Persona Engine + AnyChat.one Bridge
> **Last Updated:** 2026-12-06
> **Primary Pilot Brand:** OSEE (TOEFL ITP Official, TOEFL iBT `ibt.osee.co.id`, TOEIC, Kursus Persiapan)
> **Load-Bearing Metric:** Median CS answer time per participant inquiry **< 15 seconds** (manual baseline: 60–90s), with **> 98%** factual accuracy synced from a single FAQ source.

---

## 1. Current Progress Snapshot (Honest Status)

### Completed & Verified Locally (`v1.2.0` — Ready for Live Deploy & CS Rollout)

| Layer | Status | Key Modules | Verified Evidence |
| --- | --- | --- | --- |
| **Backend Core, Auth & Prod Hardening** | **Done** | `backend/app/main.py`, `config.py`, `auth/security.py`, `auth/rate_limit.py`, `entrypoint.sh`, `alembic/versions/001_init_postgres_pgvector.py` | Argon2id + JWT access/refresh + instant `token_version` remote revoke (`401 TOKEN_REVOKED`), brute-force login rate limiter (`429 RATE_LIMITED`), fail-fast production `SECRET_KEY` guard, hourly background 24h TTL audio purge, Postgres 17 `pgvector` + `pg_trgm` auto-migration entrypoint. |
| **OSEE Knowledge Base & Delta Sync** | **Done** | `backend/app/faq/seed_osee.py`, `faq/router.py` | 30 realistic OSEE FAQs seeded with colloquial Indonesian utterances; monotonic version delta sync (`GET /api/v1/sync/bootstrap?since_version=`) + soft-delete tombstones + inline Admin Edit + CSV bulk import & template download. |
| **Hybrid Semantic Recall (Zero-PII)** | **Done** | `backend/app/faq/slang.py`, `faq/embeddings.py`, `faq/search.py`, `evals/run_recall_eval.py` | **100-query Indonesian WA slang eval:** Recall@1 = **98.0%**, Recall@3 = **100.0%**, p50 = **29 ms**, p95 = **44 ms**. Zero raw customer query stored in any DB table (tested). |
| **AI Chat Suggests, OpenRouter UI & Tone Humanizer** | **Done** | `backend/app/llm/suggest.py`, `llm/provider_config.py`, `llm/humanizer.py`, `llm/router.py`, `alembic/versions/002_brand_ai_config.py` | `POST /api/v1/ai/suggest` reads 1–6 recent customer/CS turns (+ optional CS shorthand draft) in-memory (Zero-PII), grounds answers in Top 3 hybrid-recalled FAQs, and returns 3 distinct ready-to-send Indonesian WA replies (`✦ Utama`, `⚡ Singkat`, `👉 Follow-up`) with strict anti-hallucination numeric guard, handover flagging, and 4-tone humanizer. Supports **OpenRouter** with **explicit user model selection via live searchable catalog** (`GET /api/v1/admin/openrouter/models`, `:free` filter, zero hardcoded default model, `400 MODEL_REQUIRED` when empty) + Gemini/Groq/OpenAI/deterministic, configurable directly from Web Admin UI (`/admin/ai`) & Admin Android UI (`GET/PUT /api/v1/admin/ai-config`) with Encrypt-then-MAC (`enc1:`) API key storage at rest. **29/29 backend pytest passed.** |
| **Voice Note Engine (TTS + STT→TTS)** | **Done** | `backend/app/voice/normalizer_id.py`, `tts.py`, `stt.py`, `transcoder.py`, `router.py` | Deterministic Indonesian TTS normalizer (`Rp 350rb`, `tgl 12/12`, `09.30 WIB`, `50%`, `s/d`, phone digits, brand dictionary `OSEE→Osi`, `TOEFL iBT→Tufel ai bi ti`). Pluggable **Azure Speech F0** / **ElevenLabs Flash v2.5** / **Edge-TTS** + **Groq Whisper Large v3 Turbo** STT + filler cleaner + FFmpeg `libopus` OGG (`48kHz` mono `24k` voip, verified `OggS` + `OpusHead`) + SHA-256 clip cache + hourly 24h TTL auto-purge. |
| **AnyChat.one & WA Cloud Bridge (Track 1 + Track 2)** | **Done** | `backend/app/integrations/anychat.py`, `integrations/router.py` | Webhook secret guard (`X-AnyChat-Secret`), `active_conversations` cache (masked phone) for Android IME 1-tap recipient picker, Mode A direct `voice:true` OGG Opus dispatcher (Meta WA Cloud API v21.0 + AnyChat API + dry-run), and Track 2 `/api/v1/webhooks/anychat/auto-reply` (1–3 humanized bubbles + 2–5s delays + optional VN + strict handover on complaints/negotiation/low confidence). |
| **Executive Web Admin UI & `/download`** | **Done** | `backend/app/admin/router.py`, `backend/app/admin/templates/*.html` | Redesigned Stripe/Linear-grade light executive UI (`Plus Jakarta Sans` + `JetBrains Mono`, persistent left sidebar, `#0F766E` OSEE Deep Teal accent, inline FAQ Edit + utterances reindex, CSV upload UI, Live Recall Simulator, **AI Provider / OpenRouter Settings (`/admin/ai`) with live searchable OpenRouter catalog picker (`:free` filter, mandatory model selection) + Live AI Suggest Tester**, Live Voice Studio, Remote Revoke, AnyChat Simulator, and public mobile APK install guide at `/download`). |
| **Android IME App (`id.osee.smartcsime` v1.2.0)** | **Done** | `android-ime/app/src/main/java/id/osee/smartcsime/` (`ime/`, `reader/`, `ui/`, `data/`, `audio/`) | Auto-Read Customer Chat via strictly whitelisted `ChatScreenReaderService` (`AccessibilityService`) + `ChatNotificationListenerService` fallback + RAM-only `ChatContextStore` + `ChatBubbleExtractor` (left/right speaker detection, UI chrome & OTP/PIN filtering) + `SmartSuggestMatcher` (zero-slash live typing & offline fallback). Material You Charcoal keyboard with `✦ Suggest` 3-card strip (`[Sisip]` / `[Pecah]` / `[VN]` + live `[↻]` refresh), 5-step `OnboardingActivity` readiness checklist with Auto-Baca setup, live simulated customer chat sandbox, and **Admin Card 5 Live OpenRouter Model Picker dialog** (`ApiClient.listOpenRouterModels`, `AiConfigPolicy`, searchable catalog + `:free` filter, zero hardcoded default model, blocks Save when online provider has blank model). **19/19 JUnit passed**; compiled `v1.2.0` debug APK (`6.46 MB`). |
| **Deploy & CI Pipelines** | **Done** | `docker-compose.yml`, `backend/Dockerfile`, `deploy/docker-compose.yml`, `.github/workflows/*.yml` | Root `docker-compose.yml` (`expose: 8000` for Coolify/Traefik reverse proxy), fixed setuptools package discovery (`include = ["app*"]`), Docker entrypoint running `alembic upgrade head` (`001_init` + `002_brand_ai_config`) + proxy-aware Uvicorn, GitHub Actions CI for both Backend (real Postgres 17 `pgvector` + Alembic + pytest + 100-query eval) and Android (JUnit + APK build artifact). |

### Not Yet Done (Live Acceptance & Production Rollout)

1. **Production Hosting & Secrets:** Not yet deployed to live Coolify / VPS; live API keys (`AZURE_SPEECH_KEY`, `GROQ_API_KEY`, `GEMINI_API_KEY`, `WA_CLOUD_*` / `ANYCHAT_API_*`) are not yet configured.
2. **Live AnyChat.one Outbound Schema Spike:** `anychat.py` implements Meta WhatsApp Cloud API v21.0 (`audio.voice = true`) and a configurable AnyChat.one outbound endpoint, plus `queued_dry_run` fallback. Collaborators must run a 15-minute live test against the real AnyChat.one workspace docs/API key to confirm exact payload field names and whether AnyChat renders native green PTT voice notes or requires direct Meta WA Cloud API.
3. **Production TTS Latency SLA (< 2.5s):** Live spike with free `edge-tts` (`id-ID-GadisNeural`) produced valid 15.94s OGG Opus audio (`47.3 KB`, FFmpeg transcode `270 ms`), but `edge-tts` remote latency was `10.5s`. **Action:** configure **Azure Speech F0** (`southeastasia`, 500,000 chars/month free, official SLA, same `id-ID-GadisNeural` voice) or **ElevenLabs Flash v2.5** before production CS rollout.
4. **Physical Android Device UAT:** APK is compiled & verified via `aapt2`/`apksigner`, but has not yet been sideloaded and tested on physical CS phones (especially OEM ROMs: Xiaomi HyperOS, Samsung OneUI, Oppo ColorOS for `RECORD_AUDIO` inside `InputMethodService` and clipboard behavior in WhatsApp/AnyChat).
5. **Release Keystore Signing:** Currently builds signed `debug` APK; production rollout needs a private release keystore stored outside Git (or GitHub Actions encrypted secrets).

---

## 2. Architecture & Directory Ownership

```text
smart-cs-keyboard/
├── AGENT.md                         # This collaboration handoff & invariant contract
├── README.md                        # Quick-start & deployment overview
├── .env.example                     # Safe environment variable template (NEVER commit .env)
├── .github/workflows/
│   ├── backend-ci.yml               # Postgres 17 pgvector + Alembic + pytest + 100-query eval
│   └── android-ci.yml               # JDK 17 + JUnit + Debug APK artifact upload
├── docker-compose.yml               # Root Postgres 17 (pgvector) + FastAPI compose for Coolify/reverse proxy
├── deploy/
│   └── docker-compose.yml           # Same stack under deploy/
├── backend/
│   ├── Dockerfile                   # Python 3.12-slim + ffmpeg (libopus) + non-root appuser
│   ├── alembic/versions/            # 001_init (pgvector + pg_trgm) + 002_brand_ai_config
│   ├── app/
│   │   ├── main.py                  # FastAPI entrypoint, lifespan init + TTL audio purge
│   │   ├── config.py                # Pydantic Settings + DEFAULT_ALLOWED_PACKAGES
│   │   ├── db.py                    # Async SQLAlchemy engine + idempotent OSEE bootstrap
│   │   ├── models.py                # ORM schema (Brand, BrandAiConfig, User, Faq, FaqUtterance, VoicePersona, etc.)
│   │   ├── auth/                    # Argon2id + JWT + token_version remote revoke
│   │   ├── faq/                     # OSEE seed, WA slang normalizer, embeddings, hybrid RRF recall, delta sync
│   │   ├── llm/                     # AI Suggests, live OpenRouter catalog & encrypted config, 4-tone humanizer
│   │   ├── voice/                   # ID TTS normalizer, Azure/ElevenLabs/Edge TTS, Groq STT, FFmpeg OGG Opus
│   │   ├── integrations/            # AnyChat.one webhooks, Active Conversations, Mode A VN, Track 2 auto-reply
│   │   └── admin/                   # Server-rendered HTMX + Jinja2 + Tailwind dashboard (incl. /admin/ai)
│   ├── evals/
│   │   ├── benchmark_queries_id.json # 100 Indonesian WA slang test queries
│   │   └── run_recall_eval.py       # Automated CI gate (Recall@3 >= 90%, p95 < 250ms)
│   └── tests/                       # 29 pytest cases (auth, sync, recall, zero-PII, ai_suggest, ai_provider_config, humanizer, voice, anychat, admin)
└── android-ime/
    ├── gradlew / gradlew.bat        # Gradle 8.11.1 wrapper
    └── app/src/
        ├── main/java/id/osee/smartcsime/
        │   ├── ime/                 # SmartCsImeService, SensitiveFieldGuard, SlashMatcher, ClipboardTriggerGate
        │   ├── reader/              # ChatScreenReaderService, ChatNotificationListenerService, ChatBubbleExtractor, ChatContextStore, SmartSuggestMatcher
        │   ├── ui/                  # OnboardingActivity (Login, Sync, IME, Auto-Baca, Sandbox, Admin Live OpenRouter Model Picker)
        │   ├── data/                # Models, AiConfigPolicy, AuthPrefs, LocalFaqStore (SQLite), ApiClient (OkHttp)
        │   └── audio/               # VoiceAudioManager (M4A recorder, MediaPlayer preview, FileProvider share)
        └── test/java/id/osee/smartcsime/  # 19 JUnit tests (security, offline matcher, chat reader, AI model picker policy)
```

---

## 3. Non-Negotiable Engineering Invariants (DO NOT BREAK)

Any PR or agent edit MUST preserve these invariants and their automated tests:

1. **Zero Password / Banking Leak (`SensitiveFieldGuard.kt`):**
   - `SmartCsImeService` MUST inspect `EditorInfo.inputType`, `IME_FLAG_NO_PERSONALIZED_LEARNING`, `hintText`, and `packageName` on every `onStartInputView()`.
   - When sensitive OR outside `allowed_packages`, AI toolbar, clipboard reading, recall HTTP calls, and telemetry MUST be completely disabled (`0 bytes` outbound network).
2. **Android 12+ Paste-Toast Hygiene (`ClipboardTriggerGate`):**
   - Always check `ClipboardManager.primaryClipDescription.timestamp` and MIME type BEFORE calling `getPrimaryClip()`. Never read the same timestamp twice or stale clipboards (> 30s).
3. **Zero-PII Customer Query Retention (`backend/app/faq/search.py` & `router.py`):**
   - Raw customer messages sent to `/api/v1/recall` MUST NEVER be logged to stdout or written to any DB table (`usage_events` logs only `faq_id`, `chars_or_secs`, `latency_ms`). Verified by `test_recall_endpoint_returns_top_candidates_and_stores_zero_pii`.
4. **Anti-Hallucination Numeric Preservation (`backend/app/llm/humanizer.py`):**
   - Every numeric token (price, date, time) in `draft_text` MUST remain present in `rewritten_text`. If an LLM alters/drops numbers, fall back to deterministic humanizer. Banned robotic openers (`"Tentu saja!"`, `"Berikut adalah informasi..."`) must never appear.
5. **Instant Remote Revoke (`token_version`):**
   - Every authenticated request and token refresh validates `users.is_active == True` and `jwt.tv == users.token_version`. On `401 TOKEN_REVOKED`, Android `ApiClient` wipes tokens AND `LocalFaqStore.wipeAll()`.
6. **WhatsApp-Native Audio Contract (`transcoder.py`):**
   - All generated voice notes MUST be transcoded via FFmpeg `libopus` (`48kHz`, mono, `24k`, `-application voip`) into `.ogg` containing valid `OggS` and `OpusHead` headers, with 24-hour TTL purge (`purge_expired_audio_clips`).
7. **Scoped Auto-Read Chat Guard (`ChatContextGuard.kt` & `chat_reader_accessibility_config.xml`):**
   - Authorized by owner on 2026-12-06 so CS agents can reply with zero copy-paste / minimal typing.
   - `ChatScreenReaderService` MUST stay hard-scoped via OS `android:packageNames` AND runtime `allowed_packages` check (chat apps only — zero access to banking/browsers/settings), skip `isPassword`/`isEditable` nodes and OTP/PIN/card messages, keep chat history strictly in RAM (`ChatContextStore`, wiped on `TOKEN_REVOKED`), and never persist customer chat turns to DB (`POST /api/v1/ai/suggest` Zero-PII verified).
   - Keep other P1/Phase 2 items (Direct RVC/ElevenLabs STS, Payment Card generator, Multi-Brand UI switcher) gated until pilot passes adoption > 70%.
8. **Explicit Model Selection (No Silent Hardcoded OpenRouter Default):**
   - Admins MUST explicitly pick a model via the live searchable OpenRouter catalog (`GET /api/v1/admin/openrouter/models`, Web Admin `/admin/ai`, or Android Card 5 Model Picker) or type a slug before saving any non-`deterministic` provider (`HTTP 400 MODEL_REQUIRED` on backend; Save button blocked in Android `AiConfigPolicy.canSave`). Never silently default to a hardcoded OpenRouter model slug.
9. **Public Repo Hygiene:**
   - NEVER commit `.env`, API keys, `.keystore`/`.jks`, `android-ime/local.properties`, `.db`/`.sqlite3`, `.apk`, `.venv/`, or private infrastructure IPs.

---

## 4. Local Setup & Verification Gates

### Backend (Python 3.12+)

```bash
cd backend
python -m venv .venv
# Windows: .\.venv\Scripts\activate   |   Linux/macOS: source .venv/bin/activate
pip install -e ".[dev]"

# Mandatory Gate 1: Full test suite (must be 100% pass, 0 warnings)
pytest tests/ -v

# Mandatory Gate 2: 100-query OSEE Indonesian WA slang Recall@3 >= 90% & p95 < 250ms
python evals/run_recall_eval.py

# Run locally (Admin UI at http://127.0.0.1:8000/admin)
uvicorn app.main:app --host 0.0.0.0 --port 8000 --reload
```

### Android IME (JDK 17 + Android SDK 35)

```bash
cd android-ime
# Ensure ANDROID_HOME points to Android SDK containing platforms;android-35 and build-tools;35.0.0
# Mandatory Gate 3: JUnit security/offline matcher tests + APK compilation
./gradlew testDebugUnitTest assembleDebug --no-daemon

# Output APK:
# android-ime/app/build/outputs/apk/debug/app-debug.apk
```

---

## 5. Collaboration Roadmap (Exact Next Tasks)

Pick up in order; follow **strict TDD (RED → GREEN → REFACTOR)** and run all 3 Mandatory Gates before opening a PR:

### Next Milestone A — Production Staging Deploy & Live Providers
- [ ] Deploy `deploy/docker-compose.yml` on Coolify/VPS with HTTPS TLS 1.3 and daily Postgres backup.
- [ ] Configure `TTS_PROVIDER=azure` (`AZURE_SPEECH_KEY`, `AZURE_SPEECH_REGION=southeastasia`) and verify E2E latency < 2.5s on 5 real OSEE CS voice scripts.
- [ ] Configure `GROQ_API_KEY` (`whisper-large-v3-turbo` STT + optional Llama-3.3 humanizer) and test real Indonesian agent speech with background noise.
- [ ] Configure `LLM_PROVIDER=gemini` or `groq` and run regression tests ensuring numeric preservation stays 100%.

### Next Milestone B — Live AnyChat.one / WhatsApp Cloud API Integration
- [ ] Verify exact AnyChat.one outbound audio API payload against the live workspace (`docs.anychat.one`); update `backend/app/integrations/anychat.py` if custom headers/field names differ.
- [ ] Point AnyChat.one inbound webhook to `POST /api/v1/webhooks/anychat` (`X-AnyChat-Secret`) and verify Top 5 Active Conversations appear inside the Android IME Voice Drawer.
- [ ] Confirm recipient WhatsApp renders green native Voice Note waveform via Mode A (`voice: true` OGG Opus).
- [ ] Optionally wire AnyChat.one Chatflow to `POST /api/v1/webhooks/anychat/auto-reply` for Track 2 humanized first-line replies + human handover.

### Next Milestone C — Physical Android Device QA & OSEE CS Pilot
- [ ] Sideload APK onto 2–3 physical Android devices (target: Xiaomi HyperOS, Samsung OneUI, Oppo/Vivo, Android 13–15).
- [ ] Verify: (1) Login + Sync 30 OSEE FAQs, (2) Airplane Mode offline `/biaya-itp` < 50ms, (3) WhatsApp copy → Recall Top 3 < 500ms, (4) Hold-to-record mic → CS Wanita preview → Send VN, (5) Password/m-Banking field shows `Mode Aman` with 0 outbound HTTP requests (verify via mitmproxy/server logs), (6) Admin Remote Revoke wipes local FAQ cache on next sync.
- [ ] Run 14-day pilot with 2–3 OSEE CS agents; review missed queries weekly and add `faq_utterances` via `/admin`.

### Gated Backlog (Only After Pilot Adoption > 70%)
- [ ] Release keystore signing workflow (`assembleRelease`) + private internal APK distribution page.
- [ ] Polish QWERTY ergonomics (key repeat on hold-backspace, swipe-to-delete, haptic feedback toggle, adjustable keyboard height, or integrating `rkkr/simple-keyboard` LatinIME core directly).
- [ ] P1: Multi-Brand Switcher UI (schema `brand_id` is already ready), "Usulkan ke FAQ" button from keyboard, Direct ElevenLabs Speech-to-Speech (STS), and Quick Payment Card synced from ERP.

---

## 6. Agent & Collaborator Rules

1. **TDD First:** Never add production logic without writing a failing test and observing RED first.
2. **Real Verification Over Claims:** "Done" requires passing `pytest`, `run_recall_eval.py`, and `./gradlew testDebugUnitTest assembleDebug` — never claim fixed from syntax checks or mocked tautologies.
3. **Update `AGENT.md`:** Whenever a milestone completes, an architectural decision changes, or a new invariant is added, update Section 1 and Section 5 of this file in the same PR.
4. **Commit Style:** Use Conventional Commits (`feat:`, `fix:`, `test:`, `docs:`, `chore:`) with focused diffs.
