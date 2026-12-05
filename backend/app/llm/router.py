from __future__ import annotations

from typing import Annotated, Optional

from fastapi import APIRouter, Depends
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth.security import get_current_user
from app.db import get_session
from app.llm.humanizer import TonePreset, humanize_draft
from app.models import Brand, UsageEvent, User

router = APIRouter(tags=["llm"])


class HumanizeRequest(BaseModel):
    draft_text: str = Field(min_length=2, max_length=2000)
    tone: TonePreset = "ramah_hangat"
    context_question: Optional[str] = Field(default=None, max_length=1000)


class HumanizeResponse(BaseModel):
    rewritten_text: str
    tone: TonePreset
    provider: str
    latency_ms: int


@router.post("/api/v1/draft/humanize", response_model=HumanizeResponse)
async def humanize_endpoint(
    payload: HumanizeRequest,
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    brand = (await session.execute(select(Brand).where(Brand.id == user.default_brand_id))).scalar_one()
    rewritten, latency_ms, provider = await humanize_draft(
        draft_text=payload.draft_text,
        tone=payload.tone,
        context_question=payload.context_question,
        brand_rules=brand.system_prompt_rules,
        default_greeting=brand.default_greeting,
    )
    # Zero-PII telemetry: only char length + latency, never draft text
    session.add(
        UsageEvent(
            brand_id=brand.id,
            user_id=user.id,
            event_type="humanize",
            provider=provider,
            chars_or_secs=len(payload.draft_text),
            latency_ms=latency_ms,
        )
    )
    await session.commit()
    return HumanizeResponse(
        rewritten_text=rewritten,
        tone=payload.tone,
        provider=provider,
        latency_ms=latency_ms,
    )
