from __future__ import annotations

from typing import Annotated, Literal, Optional

from fastapi import APIRouter, Depends, HTTPException, Query, status
from pydantic import BaseModel, Field
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth.security import get_current_user, require_admin
from app.db import get_session
from app.llm.humanizer import TonePreset, humanize_draft
from app.llm.provider_config import (
    LlmProviderType,
    fetch_openrouter_models,
    mask_api_key,
    resolve_runtime_llm_config,
    upsert_brand_ai_config,
)
from app.llm.suggest import ChatTurn, SuggestStyle, generate_chat_suggestions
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


class ChatMessageIn(BaseModel):
    role: Literal["customer", "cs"] = "customer"
    text: str = Field(min_length=1, max_length=1200)


class AiSuggestRequest(BaseModel):
    messages: list[ChatMessageIn] = Field(min_length=1, max_length=10)
    cs_draft: Optional[str] = Field(default=None, max_length=600)
    source: Literal["accessibility", "notification", "clipboard", "draft", "manual"] = "accessibility"
    max_suggestions: int = Field(default=3, ge=1, le=3)


class SuggestedReplyOut(BaseModel):
    style: SuggestStyle
    label: str
    text: str
    faq_id: Optional[str] = None


class MatchedFaqSummaryOut(BaseModel):
    faq_id: str
    shortcut: str
    category: str
    title: str
    score: float


class AiSuggestResponse(BaseModel):
    suggestions: list[SuggestedReplyOut]
    matched_faqs: list[MatchedFaqSummaryOut]
    handover_flag: bool
    handover_reason: Optional[str] = None
    provider: str
    model: Optional[str] = None
    latency_ms: int


class AiConfigUpdateRequest(BaseModel):
    provider: LlmProviderType = "openrouter"
    model: Optional[str] = Field(default=None, max_length=120)
    api_key: Optional[str] = Field(default=None, max_length=512)
    clear_api_key: bool = False
    base_url: Optional[str] = Field(default=None, max_length=255)
    temperature: Optional[str] = Field(default=None, max_length=16)
    default_greeting: Optional[str] = Field(default=None, max_length=80)
    system_prompt_rules: Optional[str] = Field(default=None, max_length=4000)


class AiConfigOut(BaseModel):
    provider: str
    model: str
    has_api_key: bool
    api_key_masked: str
    base_url: str
    temperature: float
    default_greeting: str
    system_prompt_rules: str


class OpenRouterModelItemOut(BaseModel):
    id: str
    name: str
    context_length: int
    prompt_price_per_m: str
    completion_price_per_m: str
    is_free: bool


class OpenRouterModelsOut(BaseModel):
    models: list[OpenRouterModelItemOut]
    error: Optional[str] = None


@router.get("/api/v1/admin/ai-config", response_model=AiConfigOut)
async def get_ai_config_endpoint(
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    brand = (await session.execute(select(Brand).where(Brand.id == admin.default_brand_id))).scalar_one()
    cfg = await resolve_runtime_llm_config(session, brand.id)
    return AiConfigOut(
        provider=cfg.provider,
        model=cfg.model,
        has_api_key=bool(cfg.api_key),
        api_key_masked=mask_api_key(cfg.api_key),
        base_url=cfg.base_url,
        temperature=cfg.temperature,
        default_greeting=brand.default_greeting,
        system_prompt_rules=brand.system_prompt_rules,
    )


@router.put("/api/v1/admin/ai-config", response_model=AiConfigOut)
async def update_ai_config_endpoint(
    payload: AiConfigUpdateRequest,
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    try:
        await upsert_brand_ai_config(
            session=session,
            brand_id=admin.default_brand_id,
            updated_by=admin.id,
            provider=payload.provider,
            model=payload.model,
            api_key=payload.api_key,
            clear_api_key=payload.clear_api_key,
            base_url=payload.base_url,
            temperature=payload.temperature,
            default_greeting=payload.default_greeting,
            system_prompt_rules=payload.system_prompt_rules,
        )
    except ValueError as exc:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc)) from exc

    brand = (await session.execute(select(Brand).where(Brand.id == admin.default_brand_id))).scalar_one()
    cfg = await resolve_runtime_llm_config(session, brand.id)
    return AiConfigOut(
        provider=cfg.provider,
        model=cfg.model,
        has_api_key=bool(cfg.api_key),
        api_key_masked=mask_api_key(cfg.api_key),
        base_url=cfg.base_url,
        temperature=cfg.temperature,
        default_greeting=brand.default_greeting,
        system_prompt_rules=brand.system_prompt_rules,
    )


@router.get("/api/v1/admin/openrouter/models", response_model=OpenRouterModelsOut)
async def list_openrouter_models_endpoint(
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
    q: str = Query(default="", max_length=120),
    free_only: bool = Query(default=False),
    limit: int = Query(default=80, ge=1, le=200),
    refresh: bool = Query(default=False),
):
    cfg = await resolve_runtime_llm_config(session, admin.default_brand_id)
    models, err = await fetch_openrouter_models(
        api_key=cfg.api_key if cfg.provider == "openrouter" else "",
        q=q,
        free_only=free_only,
        limit=limit,
        force_refresh=refresh,
    )
    return OpenRouterModelsOut(
        models=[
            OpenRouterModelItemOut(
                id=m.id,
                name=m.name,
                context_length=m.context_length,
                prompt_price_per_m=m.prompt_price_per_m,
                completion_price_per_m=m.completion_price_per_m,
                is_free=m.is_free,
            )
            for m in models
        ],
        error=err,
    )


@router.post("/api/v1/draft/humanize", response_model=HumanizeResponse)
async def humanize_endpoint(
    payload: HumanizeRequest,
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    brand = (await session.execute(select(Brand).where(Brand.id == user.default_brand_id))).scalar_one()
    runtime_cfg = await resolve_runtime_llm_config(session, brand.id)
    rewritten, latency_ms, provider = await humanize_draft(
        draft_text=payload.draft_text,
        tone=payload.tone,
        context_question=payload.context_question,
        brand_rules=brand.system_prompt_rules,
        default_greeting=brand.default_greeting,
        runtime_cfg=runtime_cfg,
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


@router.post("/api/v1/ai/suggest", response_model=AiSuggestResponse)
async def ai_suggest_endpoint(
    payload: AiSuggestRequest,
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    brand = (await session.execute(select(Brand).where(Brand.id == user.default_brand_id))).scalar_one()
    turns = [ChatTurn(role=m.role, text=m.text) for m in payload.messages]
    result = await generate_chat_suggestions(
        session=session,
        brand_id=brand.id,
        messages=turns,
        cs_draft=payload.cs_draft,
        brand_rules=brand.system_prompt_rules,
        default_greeting=brand.default_greeting,
        max_suggestions=payload.max_suggestions,
    )
    total_chars = sum(len(m.text) for m in payload.messages) + len(payload.cs_draft or "")
    # Zero-PII telemetry: NEVER store customer chat text, cs_draft, or generated replies
    session.add(
        UsageEvent(
            brand_id=brand.id,
            user_id=user.id,
            event_type="ai_suggest",
            faq_id=result.matched_faqs[0].faq_id if result.matched_faqs else None,
            provider=f"{result.provider}:{payload.source}",
            chars_or_secs=total_chars,
            latency_ms=result.latency_ms,
        )
    )
    await session.commit()
    return AiSuggestResponse(
        suggestions=[
            SuggestedReplyOut(style=s.style, label=s.label, text=s.text, faq_id=s.faq_id)
            for s in result.suggestions
        ],
        matched_faqs=[
            MatchedFaqSummaryOut(
                faq_id=f.faq_id,
                shortcut=f.shortcut,
                category=f.category,
                title=f.title,
                score=f.score,
            )
            for f in result.matched_faqs
        ],
        handover_flag=result.handover_flag,
        handover_reason=result.handover_reason,
        provider=result.provider,
        model=result.model,
        latency_ms=result.latency_ms,
    )
