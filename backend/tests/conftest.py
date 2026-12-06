import os
import tempfile
from pathlib import Path

import pytest
import pytest_asyncio
from httpx import ASGITransport, AsyncClient


@pytest_asyncio.fixture
async def client(tmp_path: Path, monkeypatch: pytest.MonkeyPatch):
    db_file = tmp_path / "test_smart_cs.db"
    audio_dir = tmp_path / "audio_cache"
    audio_dir.mkdir(parents=True, exist_ok=True)

    monkeypatch.setenv("APP_ENV", "test")
    monkeypatch.setenv("SECRET_KEY", "test-secret-key-with-at-least-thirty-two-bytes-length-123456")
    monkeypatch.setenv("DATABASE_URL", f"sqlite+aiosqlite:///{db_file.as_posix()}")
    monkeypatch.setenv("AUDIO_CACHE_DIR", str(audio_dir))
    monkeypatch.setenv("BOOTSTRAP_ADMIN_EMAIL", "admin@osee.co.id")
    monkeypatch.setenv("BOOTSTRAP_ADMIN_PASSWORD", "AdminPass123!")
    monkeypatch.setenv("ANYCHAT_WEBHOOK_SECRET", "test-anychat-secret")
    monkeypatch.setenv("EMBEDDING_PROVIDER", "local_hash")
    monkeypatch.setenv("LLM_PROVIDER", "deterministic")
    monkeypatch.setenv("TTS_PROVIDER", "mock_tone")

    from app.auth.rate_limit import login_rate_limiter
    from app.config import get_settings
    from app.db import init_db, reset_engine
    from app.main import create_app

    login_rate_limiter.clear_all()
    get_settings.cache_clear()
    await reset_engine()
    app = create_app()
    await init_db()

    transport = ASGITransport(app=app)
    async with AsyncClient(transport=transport, base_url="http://testserver") as ac:
        yield ac

    await reset_engine()
    get_settings.cache_clear()
