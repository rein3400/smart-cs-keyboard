"""Speech-to-Text adapter: Groq Whisper Large v3 Turbo + offline mock mode."""
from __future__ import annotations

import httpx

from app.config import get_settings


async def transcribe_audio(audio_bytes: bytes, filename: str = "voice.m4a", language: str = "id") -> tuple[str, str]:
    """Transcribe CS agent voice note to Indonesian text. Returns (transcript, provider)."""
    settings = get_settings()
    provider = settings.stt_provider.lower()

    if provider == "mock":
        return "ehh anu halo kak biaya tes TOEFL ITP Rp 650rb ya buat minggu ini", "mock"

    if provider == "groq" and settings.groq_api_key:
        async with httpx.AsyncClient(timeout=20.0) as client:
            resp = await client.post(
                "https://api.groq.com/openai/v1/audio/transcriptions",
                headers={"Authorization": f"Bearer {settings.groq_api_key}"},
                data={
                    "model": settings.groq_whisper_model,
                    "language": language,
                    "response_format": "json",
                },
                files={"file": (filename, audio_bytes, "audio/mp4")},
            )
            resp.raise_for_status()
            text = (resp.json().get("text") or "").strip()
            return text, "groq"

    raise RuntimeError("STT_PROVIDER_UNCONFIGURED: set GROQ_API_KEY or STT_PROVIDER=mock")
