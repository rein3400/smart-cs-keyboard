from __future__ import annotations

import csv
import io
from typing import Annotated, Optional

from fastapi import APIRouter, Depends, File, HTTPException, Query, UploadFile, status
from pydantic import BaseModel, Field
from sqlalchemy import delete, func, select
from sqlalchemy.ext.asyncio import AsyncSession

from app.auth.security import get_current_user, require_admin
from app.config import DEFAULT_ALLOWED_PACKAGES
from app.db import get_session, next_faq_version
from app.faq.embeddings import embed_text, encode_embedding
from app.faq.search import recall_faqs
from app.faq.slang import normalize_wa_query
from app.models import Brand, Faq, FaqUtterance, UsageEvent, User, VoicePersona, utcnow

router = APIRouter(tags=["faq"])


class FaqCreateRequest(BaseModel):
    shortcut: str = Field(min_length=2, max_length=80)
    category: str = Field(min_length=2, max_length=40)
    title: str = Field(min_length=2, max_length=200)
    answer_text: str = Field(min_length=2)
    tts_override: Optional[str] = None
    utterances: list[str] = Field(default_factory=list)


class FaqUpdateRequest(BaseModel):
    shortcut: Optional[str] = None
    category: Optional[str] = None
    title: Optional[str] = None
    answer_text: Optional[str] = None
    tts_override: Optional[str] = None
    utterances: Optional[list[str]] = None


class FaqItemOut(BaseModel):
    id: str
    shortcut: str
    category: str
    title: str
    answer_text: str
    tts_override: Optional[str] = None
    version: int
    is_deleted: bool


class PersonaItemOut(BaseModel):
    id: str
    code: str
    label: str
    provider: str
    badge_color_hex: str


class BootstrapSyncResponse(BaseModel):
    server_version: int
    brand: dict
    faqs: list[FaqItemOut]
    personas: list[PersonaItemOut]
    allowed_packages: list[str]


def _normalize_shortcut(raw: str) -> str:
    s = raw.strip().lower().replace(" ", "-")
    return s if s.startswith("/") else f"/{s}"


async def _reindex_utterances(session: AsyncSession, faq: Faq, utterances: list[str]) -> None:
    await session.execute(delete(FaqUtterance).where(FaqUtterance.faq_id == faq.id))
    seen: set[str] = set()
    to_index = [faq.title, *[u.strip() for u in utterances if u and u.strip()]]
    for text in to_index:
        key = text.lower().strip()
        if not key or key in seen:
            continue
        seen.add(key)
        norm = normalize_wa_query(text)
        vec = await embed_text(norm or key)
        session.add(
            FaqUtterance(
                faq_id=faq.id,
                brand_id=faq.brand_id,
                utterance_text=text,
                normalized_text=norm,
                embedding_json=encode_embedding(vec),
            )
        )


@router.get("/api/v1/sync/bootstrap", response_model=BootstrapSyncResponse)
async def sync_bootstrap(
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
    since_version: int = Query(default=0, ge=0),
):
    brand = (await session.execute(select(Brand).where(Brand.id == user.default_brand_id))).scalar_one()
    server_ver = int(
        (
            await session.execute(
                select(func.coalesce(func.max(Faq.version), 0)).where(Faq.brand_id == brand.id)
            )
        ).scalar_one()
        or 0
    )

    faq_query = select(Faq).where(Faq.brand_id == brand.id, Faq.version > since_version).order_by(Faq.version.asc())
    if since_version == 0:
        faq_query = faq_query.where(Faq.is_deleted.is_(False))
    faqs = (await session.execute(faq_query)).scalars().all()

    personas = (
        await session.execute(
            select(VoicePersona)
            .where(VoicePersona.brand_id == brand.id, VoicePersona.is_active.is_(True))
            .order_by(VoicePersona.code.desc())
        )
    ).scalars().all()
    # Always prioritize female default persona (cs_wanita_ramah) first for CS onboarding
    personas.sort(key=lambda p: (0 if p.code == "cs_wanita_ramah" else (1 if "wanita" in p.code else 2), p.code))

    return BootstrapSyncResponse(
        server_version=server_ver,
        brand={
            "id": brand.id,
            "slug": brand.slug,
            "name": brand.name,
            "default_greeting": brand.default_greeting,
        },
        faqs=[
            FaqItemOut(
                id=f.id,
                shortcut=f.shortcut,
                category=f.category,
                title=f.title,
                answer_text=f.answer_text,
                tts_override=f.tts_override,
                version=f.version,
                is_deleted=f.is_deleted,
            )
            for f in faqs
        ],
        personas=[
            PersonaItemOut(
                id=p.id,
                code=p.code,
                label=p.label,
                provider=p.provider,
                badge_color_hex=p.badge_color_hex,
            )
            for p in personas
        ],
        allowed_packages=list(DEFAULT_ALLOWED_PACKAGES),
    )


@router.get("/api/v1/faqs", response_model=list[FaqItemOut])
async def list_faqs(
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    rows = (
        await session.execute(
            select(Faq)
            .where(Faq.brand_id == user.default_brand_id, Faq.is_deleted.is_(False))
            .order_by(Faq.category.asc(), Faq.shortcut.asc())
        )
    ).scalars().all()
    return [
        FaqItemOut(
            id=f.id,
            shortcut=f.shortcut,
            category=f.category,
            title=f.title,
            answer_text=f.answer_text,
            tts_override=f.tts_override,
            version=f.version,
            is_deleted=f.is_deleted,
        )
        for f in rows
    ]


@router.post("/api/v1/faqs", response_model=FaqItemOut, status_code=status.HTTP_201_CREATED)
async def create_faq(
    payload: FaqCreateRequest,
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    shortcut = _normalize_shortcut(payload.shortcut)
    existing = (
        await session.execute(
            select(Faq).where(Faq.brand_id == admin.default_brand_id, Faq.shortcut == shortcut)
        )
    ).scalar_one_or_none()
    if existing is not None and not existing.is_deleted:
        raise HTTPException(status_code=status.HTTP_409_CONFLICT, detail="SHORTCUT_EXISTS")

    ver = await next_faq_version(session, admin.default_brand_id)
    if existing is not None and existing.is_deleted:
        faq = existing
        faq.category = payload.category.strip().lower()
        faq.title = payload.title.strip()
        faq.answer_text = payload.answer_text.strip()
        faq.tts_override = payload.tts_override.strip() if payload.tts_override else None
        faq.is_deleted = False
        faq.version = ver
        faq.updated_by = admin.id
        faq.updated_at = utcnow()
    else:
        faq = Faq(
            brand_id=admin.default_brand_id,
            shortcut=shortcut,
            category=payload.category.strip().lower(),
            title=payload.title.strip(),
            answer_text=payload.answer_text.strip(),
            tts_override=payload.tts_override.strip() if payload.tts_override else None,
            version=ver,
            is_deleted=False,
            updated_by=admin.id,
        )
        session.add(faq)
        await session.flush()

    await _reindex_utterances(session, faq, payload.utterances)
    await session.commit()
    await session.refresh(faq)
    return FaqItemOut(
        id=faq.id,
        shortcut=faq.shortcut,
        category=faq.category,
        title=faq.title,
        answer_text=faq.answer_text,
        tts_override=faq.tts_override,
        version=faq.version,
        is_deleted=faq.is_deleted,
    )


@router.put("/api/v1/faqs/{faq_id}", response_model=FaqItemOut)
async def update_faq(
    faq_id: str,
    payload: FaqUpdateRequest,
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    faq = (
        await session.execute(
            select(Faq).where(Faq.id == faq_id, Faq.brand_id == admin.default_brand_id)
        )
    ).scalar_one_or_none()
    if faq is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="FAQ_NOT_FOUND")

    if payload.shortcut is not None:
        faq.shortcut = _normalize_shortcut(payload.shortcut)
    if payload.category is not None:
        faq.category = payload.category.strip().lower()
    if payload.title is not None:
        faq.title = payload.title.strip()
    if payload.answer_text is not None:
        faq.answer_text = payload.answer_text.strip()
    if payload.tts_override is not None:
        faq.tts_override = payload.tts_override.strip() or None

    faq.version = await next_faq_version(session, admin.default_brand_id)
    faq.updated_by = admin.id
    faq.updated_at = utcnow()

    if payload.utterances is not None:
        await _reindex_utterances(session, faq, payload.utterances)

    await session.commit()
    await session.refresh(faq)
    return FaqItemOut(
        id=faq.id,
        shortcut=faq.shortcut,
        category=faq.category,
        title=faq.title,
        answer_text=faq.answer_text,
        tts_override=faq.tts_override,
        version=faq.version,
        is_deleted=faq.is_deleted,
    )


@router.delete("/api/v1/faqs/{faq_id}")
async def delete_faq(
    faq_id: str,
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    faq = (
        await session.execute(
            select(Faq).where(Faq.id == faq_id, Faq.brand_id == admin.default_brand_id)
        )
    ).scalar_one_or_none()
    if faq is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="FAQ_NOT_FOUND")

    faq.is_deleted = True
    faq.version = await next_faq_version(session, admin.default_brand_id)
    faq.updated_by = admin.id
    faq.updated_at = utcnow()
    await session.execute(delete(FaqUtterance).where(FaqUtterance.faq_id == faq.id))
    await session.commit()
    return {"status": "deleted", "id": faq.id, "version": faq.version}


@router.post("/api/v1/faqs/import-csv")
async def import_faqs_csv(
    admin: Annotated[User, Depends(require_admin)],
    session: Annotated[AsyncSession, Depends(get_session)],
    file: UploadFile = File(...),
):
    raw = (await file.read()).decode("utf-8-sig", errors="replace")
    reader = csv.DictReader(io.StringIO(raw))
    required = {"shortcut", "category", "title", "answer_text"}
    if not reader.fieldnames or not required.issubset(set(reader.fieldnames)):
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail=f"CSV_COLUMNS_REQUIRED: {sorted(required)}",
        )

    imported = 0
    for row in reader:
        shortcut = _normalize_shortcut(row["shortcut"])
        if len(shortcut) < 2 or not row["answer_text"].strip():
            continue
        utterances = [u.strip() for u in (row.get("utterances") or "").split("|") if u.strip()]
        existing = (
            await session.execute(
                select(Faq).where(Faq.brand_id == admin.default_brand_id, Faq.shortcut == shortcut)
            )
        ).scalar_one_or_none()
        ver = await next_faq_version(session, admin.default_brand_id)
        if existing is None:
            faq = Faq(
                brand_id=admin.default_brand_id,
                shortcut=shortcut,
                category=row["category"].strip().lower(),
                title=row["title"].strip(),
                answer_text=row["answer_text"].strip(),
                tts_override=(row.get("tts_override") or "").strip() or None,
                version=ver,
                is_deleted=False,
                updated_by=admin.id,
            )
            session.add(faq)
            await session.flush()
        else:
            faq = existing
            faq.category = row["category"].strip().lower()
            faq.title = row["title"].strip()
            faq.answer_text = row["answer_text"].strip()
            faq.is_deleted = False
            faq.version = ver
            faq.updated_by = admin.id
            faq.updated_at = utcnow()
        await _reindex_utterances(session, faq, utterances)
        imported += 1

    await session.commit()
    return {"status": "ok", "imported": imported}


class RecallRequest(BaseModel):
    query: str = Field(min_length=1, max_length=1500)
    top_k: int = Field(default=3, ge=1, le=5)


class RecallCandidateOut(BaseModel):
    faq_id: str
    shortcut: str
    category: str
    title: str
    answer_text: str
    score: float
    match_reason: str


class RecallResponse(BaseModel):
    latency_ms: int
    candidates: list[RecallCandidateOut]


@router.post("/api/v1/recall", response_model=RecallResponse)
async def recall_endpoint(
    payload: RecallRequest,
    user: Annotated[User, Depends(get_current_user)],
    session: Annotated[AsyncSession, Depends(get_session)],
):
    cands, latency_ms = await recall_faqs(
        session=session,
        brand_id=user.default_brand_id,
        raw_query=payload.query,
        top_k=payload.top_k,
    )
    # Zero-PII telemetry: store only top faq_id and latency, NEVER raw customer query
    session.add(
        UsageEvent(
            brand_id=user.default_brand_id,
            user_id=user.id,
            event_type="recall",
            faq_id=cands[0].faq_id if cands else None,
            provider="hybrid_rrf",
            chars_or_secs=len(payload.query),
            latency_ms=latency_ms,
        )
    )
    await session.commit()
    return RecallResponse(
        latency_ms=latency_ms,
        candidates=[
            RecallCandidateOut(
                faq_id=c.faq_id,
                shortcut=c.shortcut,
                category=c.category,
                title=c.title,
                answer_text=c.answer_text,
                score=c.score,
                match_reason=c.match_reason,
            )
            for c in cands
        ],
    )
