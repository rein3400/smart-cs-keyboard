from __future__ import annotations

from contextlib import asynccontextmanager

from fastapi import FastAPI

from app.admin.router import router as admin_router
from app.auth.router import router as auth_router
from app.config import get_settings
from app.db import init_db
from app.faq.router import router as faq_router
from app.integrations.router import router as integrations_router
from app.llm.router import router as llm_router
from app.voice.router import purge_expired_audio_clips, router as voice_router


@asynccontextmanager
async def lifespan(_app: FastAPI):
    await init_db()
    await purge_expired_audio_clips()
    yield


def create_app() -> FastAPI:
    settings = get_settings()
    app = FastAPI(title=settings.app_name, version="1.0.0", lifespan=lifespan)

    @app.get("/healthz")
    async def healthz():
        return {"status": "ok", "service": "smart-cs-backend", "env": settings.app_env}

    app.include_router(admin_router)
    app.include_router(auth_router)
    app.include_router(faq_router)
    app.include_router(llm_router)
    app.include_router(voice_router)
    app.include_router(integrations_router)
    return app


app = create_app()
