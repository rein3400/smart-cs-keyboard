# OSEE Smart CS AI Keyboard (Android IME + Backend + Voice Note + AnyChat.one Bridge)

Monorepo lengkap untuk tim Customer Service **OSEE** (TOEFL ITP, TOEFL iBT `ibt.osee.co.id`, Kursus Persiapan, TOEIC):

1. **`backend/` (FastAPI + PostgreSQL 17 `pgvector`/`pg_trgm` + HTMX Admin UI)**
   - **Auth & Remote Revoke:** Argon2id + JWT Access/Refresh + `token_version` (1 klik Revoke di Admin UI langsung memutus HP CS dan menghapus cache FAQ lokal).
   - **30 Seed FAQ OSEE + Delta Sync:** Endpoint `/api/v1/sync/bootstrap?since_version=` untuk cache offline Android + CSV bulk import.
   - **Hybrid Semantic Recall (Zero-PII):** Normalisasi slang WhatsApp Indonesia + RRF (`pgvector` + trigram + lexical overlap). Query mentah peserta tidak pernah disimpan ke DB/log.
   - **AI Tone Humanizer:** 4 preset nada WA Indonesia (`ramah_hangat`, `santai_wa`, `formal`, `singkat`) dengan guard anti-halusinasi angka/tanggal.
   - **Voice Note Persona Engine:** Deterministic Indonesian Text Normalizer (`Rp 350rb`, `tgl 12/12`, `09.30 WIB`, kamus `OSEE→Osi`, `TOEFL iBT→Tufel ai bi ti`, `QRIS→Kyu Ris`) + Pluggable TTS (**Azure Speech F0 500k char/bln GRATIS**, **ElevenLabs Flash v2.5**, atau **Edge-TTS**) + **Groq Whisper Large v3 Turbo** STT→TTS + FFmpeg **`libopus` OGG** native WhatsApp + cache SHA-256 + auto-purge TTL 24 jam.
   - **AnyChat.one & WA Cloud API Bridge (Track 1 Mode A + Track 2):**
     - `POST /api/v1/webhooks/anychat`: catat Active Conversations untuk 1-tap picker di Voice Drawer Android IME.
     - `POST /api/v1/integrations/anychat/send-voice`: kirim native Voice Note (`voice: true`, OGG Opus).
     - `POST /api/v1/webhooks/anychat/auto-reply`: Track 2 humanized first-line responder (bubble splitting 1–3 pesan + jeda 2–5 detik + opsional VN + handover otomatis untuk komplain/negosiasi/low-confidence).
   - **Admin Dashboard (`/admin`):** Server-rendered FastAPI + Jinja2 + HTMX + Tailwind di container yang sama.

2. **`android-ime/` (Kotlin Android IME — `id.osee.smartcsime`, minSdk 26 / targetSdk 35)**
   - **3-Zone Ergonomic IME:** Action Toolbar (44dp) + Smart Candidate Strip (long-press preview penuh + `[Sisip]` + `[VN]`) + QWERTY & Switchable Drawers (FAQ Offline, Voice Note Persona, Tone Humanizer) + tombol 1-tap kembali ke **Gboard**.
   - **Security Guard (`SensitiveFieldGuard`):** Mematikan total AI & clipboard pada seluruh kolom password/PIN/OTP/kartu, `IME_FLAG_NO_PERSONALIZED_LEARNING`, dan aplikasi non-whitelist (mobile banking).
   - **Clipboard Gate (`ClipboardTriggerGate`):** Android 12+ paste-toast-safe via pemeriksaan `primaryClipDescription.timestamp`.
   - **Onboarding Companion Activity:** Setup URL server, Login CS, Sync FAQ offline, aktivasi IME, dan izin runtime `RECORD_AUDIO` Android 14+.

---

## Menjalankan Backend Lokal

```powershell
cd backend
copy ..\.env.example .env
.\.venv\Scripts\python.exe -m uvicorn app.main:app --host 0.0.0.0 --port 8000 --reload
```

Buka Admin UI di `http://127.0.0.1:8000/admin` (default seed login dari `.env`: `admin@osee.co.id` / `ChangeMe123!`).

## Menjalankan Test & Benchmark Gate

```powershell
# Backend unit + integration + Zero-PII + OGG Opus + Admin UI tests
cd backend
.\.venv\Scripts\python.exe -m pytest tests/ -v

# 100-query Indonesian WA slang Recall@3 >= 90% eval gate
.\.venv\Scripts\python.exe evals/run_recall_eval.py

# Android IME JUnit tests + Compile Debug APK
cd ..\android-ime
$env:ANDROID_HOME = "<PATH_TO_ANDROID_SDK>"
.\gradlew.bat testDebugUnitTest assembleDebug --no-daemon
```

APK hasil kompilasi: `android-ime/app/build/outputs/apk/debug/app-debug.apk`.

## Deploy ke Coolify / Docker Compose

1. Point Coolify Docker Compose service ke `deploy/docker-compose.yml`.
2. Isi env wajib di Coolify: `SECRET_KEY`, `POSTGRES_PASSWORD`, `BOOTSTRAP_ADMIN_PASSWORD`, `ANYCHAT_WEBHOOK_SECRET`, `PUBLIC_BASE_URL`.
3. Untuk latensi Voice Note produksi < 2,5 detik: isi `TTS_PROVIDER=azure`, `AZURE_SPEECH_KEY`, `AZURE_SPEECH_REGION=southeastasia` (Free Tier F0: 500.000 karakter/bulan gratis, suara `id-ID-GadisNeural`) dan `GROQ_API_KEY` (Whisper Large v3 Turbo STT + Llama-3.3 Humanizer).
4. Untuk native Voice Note hijau via WhatsApp Cloud API / AnyChat.one: isi `WA_CLOUD_PHONE_NUMBER_ID` + `WA_CLOUD_ACCESS_TOKEN` atau `ANYCHAT_API_BASE_URL` + `ANYCHAT_API_KEY`, lalu arahkan webhook inbound AnyChat.one ke `POST <PUBLIC_BASE_URL>/api/v1/webhooks/anychat` dengan header `X-AnyChat-Secret`.
