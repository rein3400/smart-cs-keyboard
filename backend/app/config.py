from __future__ import annotations

from functools import lru_cache
from pathlib import Path
from typing import List

from pydantic_settings import BaseSettings, SettingsConfigDict

DEFAULT_ALLOWED_PACKAGES: List[str] = [
    "com.whatsapp",
    "com.whatsapp.w4b",
    "com.instagram.android",
    "org.telegram.messenger",
    "com.facebook.orca",
    "one.anychat.app",
    "com.anychat.app",
    "id.osee.smartcsime",
]

_INSECURE_SECRET_PREFIXES = (
    "dev-insecure",
    "change-me",
    "secret",
)


class Settings(BaseSettings):
    model_config = SettingsConfigDict(env_file=".env", env_file_encoding="utf-8", extra="ignore")

    app_env: str = "development"
    app_name: str = "Smart CS AI Keyboard (OSEE)"
    secret_key: str = "dev-insecure-secret-key-change-before-production-000000"
    database_url: str = "sqlite+aiosqlite:///./data/smart_cs.db"

    access_token_expire_minutes: int = 60
    refresh_token_expire_days: int = 14
    audio_cache_dir: str = "./data/audio_cache"
    audio_ttl_hours: int = 24
    public_base_url: str = "http://127.0.0.1:8000"
    apk_download_url: str = (
        "https://github.com/rein3400/smart-cs-keyboard/releases/download/v1.2.0/"
        "osee-smart-cs-keyboard-v1.2.0.apk"
    )

    bootstrap_admin_email: str = "admin@osee.co.id"
    bootstrap_admin_password: str = "ChangeMe123!"
    bootstrap_brand_slug: str = "osee"
    bootstrap_brand_name: str = "OSEE (Express English Hub & iBT)"

    embedding_provider: str = "local_hash"  # local_hash | gemini | openai
    openrouter_api_key: str = ""
    openrouter_model: str = ""
    gemini_api_key: str = ""
    openai_api_key: str = ""
    groq_api_key: str = ""
    llm_provider: str = "deterministic"  # deterministic | openrouter | gemini | groq | openai

    tts_provider: str = "edge"  # azure | elevenlabs | edge | mock_tone
    azure_speech_key: str = ""
    azure_speech_region: str = "southeastasia"
    elevenlabs_api_key: str = ""
    elevenlabs_model_id: str = "eleven_flash_v2_5"
    stt_provider: str = "groq"  # groq | mock
    groq_whisper_model: str = "whisper-large-v3-turbo"
    ffmpeg_bin: str = ""

    anychat_webhook_secret: str = "dev-anychat-webhook-secret"
    anychat_api_base_url: str = ""
    anychat_api_key: str = ""
    wa_cloud_phone_number_id: str = ""
    wa_cloud_access_token: str = ""

    @property
    def audio_cache_path(self) -> Path:
        p = Path(self.audio_cache_dir)
        p.mkdir(parents=True, exist_ok=True)
        return p


@lru_cache
def get_settings() -> Settings:
    return Settings()


def validate_runtime_security() -> None:
    """Fail fast on production boot if SECRET_KEY is missing, too short, or still default."""
    settings = get_settings()
    if settings.app_env.lower() == "production":
        key = (settings.secret_key or "").strip()
        if len(key) < 32 or any(key.lower().startswith(p) for p in _INSECURE_SECRET_PREFIXES):
            raise RuntimeError(
                "INSECURE_SECRET_KEY: Set a unique >=32-char SECRET_KEY env var for APP_ENV=production."
            )
