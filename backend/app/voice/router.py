from __future__ import annotations

import hashlib
import time
from datetime import timedelta
from pathlib import Path
from typing import Annotated, Optional

from fastapi import APIRouter, Depends, File, Form, HTTPException, UploadFile, status
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field
from sqlalchemy import delete, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth.security import get_current_user, require_admin
from app.config import get_settings
from app.db import get_session, get_session_factory
from app.llm.humanizer import clean_speech_fillers
from app.models import AudioClip, PronunciationRule, UsageEvent, User, VoicePersona, new_uuid, utcnow
from app.voice.normalizer_id import normalize_text_for_tts
from app.voice.stt import transcribe_audio
from app.voice.transcoder import transcode_to_ogg_opus
from app.voice.tts import synthesize_raw_audio

router = APIRouter(tags=["voice"])


class TtsRequest(BaseModel):
    text: str = Field(min_length=1, max_length=2500)
    persona_id: Optional[str] = None
    faq_id: Optional[str] = None


class TtsResponse(BaseModel):
    audio_id: str
    download_url: str
    mime_type: str = "audio/ogg"
    duration_ms: int
    normalized_text: str
    provider: str
    cache_hit: bool
    latency_ms: int


class SttToTtsResponse(TtsResponse):
    raw_transcript: str
    cleaned_transcript: str
    stt_provider: str


class PersonaCreateRequest(BaseModel):
    code: str = Field(min_length=2, max_length=64)
    label: str = Field(min_length=2, max_length=80)
    provider: str = Field(default="edge", pattern="^(azure|elevenlabs|edge)$")
    voice_id: str = Field(min_length=2, max_length=120)
    speaking_rate: str = "+3%"
    pitch: str = "+0Hz"
    badge_color_hex: str = "#EC4899"


class PronunciationCreateRequest(BaseModel):
    source_term: str = Field(min_length=1, max_length=120)
    spoken_form: str = Field(min_length=1, max_length=200)
    is_regex: bool = False
    priority: int = 100


async def resolve_persona(session: AsyncSession, brand_id: str, persona_id: Optional[str]) -> VoicePersona:
    if persona_id:
        p = (
            await session.execute(
                select(VoicePersona).where(
                    VoicePersona.id == persona_id,
                    VoicePersona.brand_id == brand_id,
                    VoicePersona.is_active.is_(True),
                )
            )
        ).scalar_one_or_none()
        if p is not None:
            return p
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="PERSONA_NOT_FOUND")
    p = (
        await session.execute(
            select(VoicePersona)
            .where(VoicePersona.brand_id == brand_id, VoicePersona.is_active.is_(True))
            .order_by(VoicePersona.code.asc())
        )
    ).scalars().first()
    if p is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="NO_ACTIVE_PERSONA")
    return p


async def synthesize_ogg_clip(
    session: AsyncSession,
    brand_id: str,
    user_id: Optional[str],
    raw_text: str,
    persona: VoicePersona,
    faq_id: Optional[str] = None,
) -> tuple[AudioClip, str, str, bool, int]:
    """Normalize Indonesian text, check TTS cache, synthesize, and transcode to WhatsApp OGG Opus."""
    t0 = time.perf_counter()
    settings = get_settings()

    rules_rows = (
        await session.execute(
            select(PronunciationRule)
            .where(PronunciationRule.brand_id == brand_id)
            .order_by(PronunciationRule.priority.asc())
        )
    ).scalars().all()
    rules = [(r.source_term, r.spoken_form, r.is_regex) for r in rules_rows]
    normalized = normalize_text_for_tts(raw_text, rules)

    effective_provider = (
        "mock_tone" if settings.tts_provider.lower() == "mock_tone" else persona.provider.lower()
    )
    cache_key = hashlib.sha256(
        f"{brand_id}|{persona.id}|{effective_provider}|{persona.voice_id}|{persona.speaking_rate}|{persona.pitch}|{normalized}".encode(
            "utf-8"
        )
    ).hexdigest()

    now = utcnow()
    cached = (
        await session.execute(
            select(AudioClip).where(
                AudioClip.cache_key == cache_key,
                AudioClip.brand_id == brand_id,
                AudioClip.expires_at > now,
            )
        )
    ).scalars().first()
    if cached is not None and Path(cached.file_path).exists():
        ms = max(1, int((time.perf_counter() - t0) * 1000))
        return cached, normalized, effective_provider, True, ms

    clip_id = new_uuid()
    cache_dir = settings.audio_cache_path
    tmp_stem = cache_dir / f"tmp_{clip_id}"
    ogg_path = cache_dir / f"{clip_id}.ogg"

    raw_audio_path: Optional[Path] = None
    try:
        raw_audio_path, used_provider = await synthesize_raw_audio(
            text=normalized,
            provider=persona.provider,
            voice_id=persona.voice_id,
            speaking_rate=persona.speaking_rate,
            pitch=persona.pitch,
            tmp_stem=tmp_stem,
        )
        duration_ms = transcode_to_ogg_opus(raw_audio_path, ogg_path)
    finally:
        if raw_audio_path is not None and raw_audio_path.exists():
            raw_audio_path.unlink(missing_ok=True)

    clip = AudioClip(
        id=clip_id,
        brand_id=brand_id,
        created_by=user_id,
        cache_key=cache_key,
        file_path=str(ogg_path),
        duration_ms=duration_ms,
        transcript=normalized,
        expires_at=now + timedelta(hours=settings.audio_ttl_hours),
    )
    session.add(clip)
    ms = max(1, int((time.perf_counter() - t0) * 1000))
    session.add(
        UsageEvent(
            brand_id=brand_id,
            user_id=user_id,
            event_type="tts",
            faq_id=faq_id,
            provider=used_provider,
            chars_or_secs=len(normalized),
            latency_ms=ms,
        )
    )
    await session.commit()
    return clip, normalized, used_provider, False, ms


async def purge_expired_audio_clips() -> int:
    """Delete expired OGG clips from disk and DB (24h TTL privacy & storage hygiene)."""
    factory = get_session_factory()
    now = utcnow()
    purged = 0
    async with factory() as session:
        expired = (
            await session.execute(select(AudioClip).where(AudioClip.expires_at <= now))
        ).scalars().all()
        for clip in expired:
            Path(clip.file_path).unlink(missing_ok=True)
            await session.delete(clip)
            purged += 1
        await session.commit()
    return purged


@router.post("/api/v1/voice/tts", response_model=TtsResponse)
async def voice_tts(
    payload: TtsRequest,
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    persona = await resolve_persona(session, user.default_brand_id, payload.persona_id)
    clip, normalized, provider, cache_hit, ms = await synthesize_ogg_clip(
        session=session,
        brand_id=user.default_brand_id,
        user_id=user.id,
        raw_text=payload.text,
        persona=persona,
        faq_id=payload.faq_id,
    )
    return TtsResponse(
        audio_id=clip.id,
        download_url=f"/api/v1/voice/audio/{clip.id}.ogg",
        duration_ms=clip.duration_ms,
        normalized_text=normalized,
        provider=provider,
        cache_hit=cache_hit,
        latency_ms=ms,
    )


@router.post("/api/v1/voice/stt-to-tts", response_model=SttToTtsResponse)
async def voice_stt_to_tts(
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
    file: UploadFile = File(...),
    persona_id: Optional[str] = Form(default=None),
    clean_fillers: bool = Form(default=True),
):
    t0 = time.perf_counter()
    audio_bytes = await file.read()
    if not audio_bytes or len(audio_bytes) > 5 * 1024 * 1024:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="AUDIO_SIZE_INVALID")

    try:
        raw_transcript, stt_provider = await transcribe_audio(
            audio_bytes=audio_bytes,
            filename=file.filename or "voice.m4a",
            language="id",
        )
    except RuntimeError as exc:
        raise HTTPException(status_code=status.HTTP_503_SERVICE_UNAVAILABLE, detail=str(exc)) from exc

    cleaned = clean_speech_fillers(raw_transcript) if clean_fillers else raw_transcript
    if not cleaned:
        raise HTTPException(status_code=status.HTTP_422_UNPROCESSABLE_ENTITY, detail="EMPTY_SPEECH")

    persona = await resolve_persona(session, user.default_brand_id, persona_id)
    clip, normalized, tts_provider, cache_hit, _ = await synthesize_ogg_clip(
        session=session,
        brand_id=user.default_brand_id,
        user_id=user.id,
        raw_text=cleaned,
        persona=persona,
    )
    total_ms = max(1, int((time.perf_counter() - t0) * 1000))
    return SttToTtsResponse(
        audio_id=clip.id,
        download_url=f"/api/v1/voice/audio/{clip.id}.ogg",
        duration_ms=clip.duration_ms,
        normalized_text=normalized,
        provider=tts_provider,
        cache_hit=cache_hit,
        latency_ms=total_ms,
        raw_transcript=raw_transcript,
        cleaned_transcript=cleaned,
        stt_provider=stt_provider,
    )


@router.get("/api/v1/voice/audio/{clip_id}.ogg")
async def download_audio_clip(
    clip_id: str,
    session: Annotated[AsyncSession, Depends(get_session)],
):
    """Stream cached OGG Opus clip (used by Android Mini Player, Admin preview, and AnyChat media fetch)."""
    clip = (await session.execute(select(AudioClip).where(AudioClip.id == clip_id))).scalar_one_or_none()
    if clip is None or not Path(clip.file_path).exists():
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="AUDIO_NOT_FOUND")
    return FileResponse(
        path=clip.file_path,
        media_type="audio/ogg",
        filename=f"osee-vn-{clip.id[:8]}.ogg",
    )


@router.post("/api/v1/voice/personas", status_code=status.HTTP_201_CREATED)
async def create_persona(
    payload: PersonaCreateRequest,
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    p = VoicePersona(
        brand_id=admin.default_brand_id,
        code=payload.code.strip().lower(),
        label=payload.label.strip(),
        provider=payload.provider,
        voice_id=payload.voice_id.strip(),
        speaking_rate=payload.speaking_rate.strip(),
        pitch=payload.pitch.strip(),
        badge_color_hex=payload.badge_color_hex.strip(),
        is_active=True,
    )
    session.add(p)
    await session.commit()
    await session.refresh(p)
    return {"id": p.id, "code": p.code, "label": p.label}


@router.post("/api/v1/voice/pronunciation", status_code=status.HTTP_201_CREATED)
async def create_pronunciation_rule(
    payload: PronunciationCreateRequest,
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    rule = PronunciationRule(
        brand_id=admin.default_brand_id,
        source_term=payload.source_term.strip(),
        spoken_form=payload.spoken_form.strip(),
        is_regex=payload.is_regex,
        priority=payload.priority,
    )
    session.add(rule)
    await session.commit()
    await session.refresh(rule)
    return {"id": rule.id, "source_term": rule.source_term, "spoken_form": rule.spoken_form}


@router.delete("/api/v1/voice/pronunciation/{rule_id}")
async def delete_pronunciation_rule(
    rule_id: str,
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    await session.execute(
        delete(PronunciationRule).where(
            PronunciationRule.id == rule_id,
            PronunciationRule.brand_id == admin.default_brand_id,
        )
    )
    await session.commit()
    return {"status": "deleted"}
