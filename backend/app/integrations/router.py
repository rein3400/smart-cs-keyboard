from __future__ import annotations

import hmac
from typing import Annotated, Optional

from fastapi import APIRouter, Depends, Header, HTTPException, Query, status
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth.security import get_current_user
from app.config import get_settings
from app.db import get_session
from app.faq.search import recall_faqs
from app.integrations.anychat import (
    detect_handover_trigger,
    dispatch_native_voice_note,
    split_into_human_bubbles,
    upsert_active_conversation,
)
from app.models import ActiveConversation, AudioClip, Brand, UsageEvent, User
from app.voice.router import resolve_persona, synthesize_ogg_clip

router = APIRouter(tags=["integrations"])


class AnyChatInboundPayload(BaseModel):
    conversation_id: str = Field(min_length=1, max_length=160)
    contact_name: str = Field(default="Peserta", max_length=160)
    phone: str = Field(default="", max_length=40)
    message: str = Field(default="", max_length=2000)
    brand_slug: Optional[str] = None
    include_voice: bool = False
    persona_id: Optional[str] = None


class SendVoiceRequest(BaseModel):
    audio_id: str
    external_conv_id: str


def _verify_webhook_secret(provided: Optional[str]) -> None:
    expected = get_settings().anychat_webhook_secret
    if not provided or not hmac.compare_digest(provided, expected):
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="INVALID_WEBHOOK_SECRET")


async def _resolve_brand(session: AsyncSession, slug: Optional[str]) -> Brand:
    target = slug or get_settings().bootstrap_brand_slug
    brand = (await session.execute(select(Brand).where(Brand.slug == target))).scalar_one_or_none()
    if brand is None:
        brand = (await session.execute(select(Brand))).scalars().first()
    if brand is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="BRAND_NOT_FOUND")
    return brand


@router.post("/api/v1/webhooks/anychat")
async def anychat_inbound_webhook(
    payload: AnyChatInboundPayload,
    session: Annotated[AsyncSession, Depends(get_session)],
    x_anychat_secret: Annotated[Optional[str], Header()] = None,
):
    """Receive inbound AnyChat.one chat event and refresh Active Conversations for Android IME VN picker."""
    _verify_webhook_secret(x_anychat_secret)
    brand = await _resolve_brand(session, payload.brand_slug)
    conv = await upsert_active_conversation(
        session=session,
        brand_id=brand.id,
        external_conv_id=payload.conversation_id,
        contact_name=payload.contact_name,
        phone=payload.phone,
        message=payload.message,
    )
    await session.commit()
    return {
        "status": "recorded",
        "conversation_id": conv.external_conv_id,
        "phone_masked": conv.phone_masked,
    }


@router.post("/api/v1/webhooks/anychat/auto-reply")
async def anychat_humanized_auto_reply(
    payload: AnyChatInboundPayload,
    session: Annotated[AsyncSession, Depends(get_session)],
    x_anychat_secret: Annotated[Optional[str], Header()] = None,
):
    """Track 2: Humanized first-line responder (bubble split + 2-5s delay + optional VN + strict handover)."""
    _verify_webhook_secret(x_anychat_secret)
    brand = await _resolve_brand(session, payload.brand_slug)
    await upsert_active_conversation(
        session=session,
        brand_id=brand.id,
        external_conv_id=payload.conversation_id,
        contact_name=payload.contact_name,
        phone=payload.phone,
        message=payload.message,
    )

    cands, latency_ms = await recall_faqs(session, brand.id, payload.message, top_k=3)
    top = cands[0] if cands else None
    handover_reason = detect_handover_trigger(
        payload.message,
        top.category if top else None,
        top.score if top else 0.0,
    )

    if handover_reason is not None or top is None:
        await session.commit()
        return {
            "action": "handover_to_human",
            "handover_reason": handover_reason or "no_match",
            "confidence": top.score if top else 0.0,
            "suggested_faq_shortcut": top.shortcut if top else None,
            "bubbles": [],
            "voice_note_url": None,
            "latency_ms": latency_ms,
        }

    bubbles = split_into_human_bubbles(top.answer_text, max_bubbles=3)
    voice_url: Optional[str] = None
    if payload.include_voice:
        persona = await resolve_persona(session, brand.id, payload.persona_id)
        clip, _, _, _, _ = await synthesize_ogg_clip(
            session=session,
            brand_id=brand.id,
            user_id=None,
            raw_text=top.answer_text,
            persona=persona,
            faq_id=top.faq_id,
        )
        voice_url = f"{get_settings().public_base_url.rstrip('/')}/api/v1/voice/audio/{clip.id}.ogg"
    else:
        await session.commit()

    return {
        "action": "reply",
        "matched_faq_shortcut": top.shortcut,
        "confidence": top.score,
        "bubbles": bubbles,
        "voice_note_url": voice_url,
        "latency_ms": latency_ms,
    }


@router.get("/api/v1/integrations/anychat/conversations")
async def list_active_conversations(
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
    limit: int = Query(default=5, ge=1, le=20),
):
    rows = (
        await session.execute(
            select(ActiveConversation)
            .where(ActiveConversation.brand_id == user.default_brand_id)
            .order_by(ActiveConversation.last_inbound_at.desc())
            .limit(limit)
        )
    ).scalars().all()
    return {
        "conversations": [
            {
                "external_conv_id": c.external_conv_id,
                "contact_name": c.contact_name,
                "phone_masked": c.phone_masked,
                "last_snippet": c.last_snippet,
                "last_inbound_at": c.last_inbound_at.isoformat(),
            }
            for c in rows
        ]
    }


@router.post("/api/v1/integrations/anychat/send-voice")
async def send_voice_to_conversation(
    payload: SendVoiceRequest,
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    clip = (
        await session.execute(
            select(AudioClip).where(
                AudioClip.id == payload.audio_id,
                AudioClip.brand_id == user.default_brand_id,
            )
        )
    ).scalar_one_or_none()
    if clip is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="AUDIO_NOT_FOUND")

    conv = (
        await session.execute(
            select(ActiveConversation).where(
                ActiveConversation.brand_id == user.default_brand_id,
                ActiveConversation.external_conv_id == payload.external_conv_id,
            )
        )
    ).scalar_one_or_none()
    if conv is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="CONVERSATION_NOT_FOUND")

    result = await dispatch_native_voice_note(clip, conv)
    session.add(
        UsageEvent(
            brand_id=user.default_brand_id,
            user_id=user.id,
            event_type="vn_send_api",
            provider=result.get("channel", "dry_run"),
            chars_or_secs=max(1, clip.duration_ms // 1000),
            latency_ms=0,
        )
    )
    await session.commit()
    return result
