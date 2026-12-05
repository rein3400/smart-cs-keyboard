"""Async SQLAlchemy engine, session dependency, and idempotent OSEE bootstrap seeding."""
from __future__ import annotations

from pathlib import Path
from typing import AsyncGenerator

from sqlalchemy import func, select
from sqlalchemy.ext.asyncio import AsyncEngine, AsyncSession, async_sessionmaker, create_async_engine

from app.config import get_settings
from app.models import Base, Brand, Faq, FaqUtterance, PronunciationRule, User, VoicePersona

_engine: AsyncEngine | None = None
_session_factory: async_sessionmaker[AsyncSession] | None = None


def get_engine() -> AsyncEngine:
    global _engine, _session_factory
    if _engine is None:
        settings = get_settings()
        url = settings.database_url
        if url.startswith("sqlite+aiosqlite:///"):
            rel_path = url.replace("sqlite+aiosqlite:///", "")
            if rel_path and rel_path != ":memory:":
                Path(rel_path).parent.mkdir(parents=True, exist_ok=True)
        _engine = create_async_engine(url, future=True)
        _session_factory = async_sessionmaker(_engine, expire_on_commit=False, class_=AsyncSession)
    return _engine


def get_session_factory() -> async_sessionmaker[AsyncSession]:
    get_engine()
    assert _session_factory is not None
    return _session_factory


async def reset_engine() -> None:
    global _engine, _session_factory
    if _engine is not None:
        await _engine.dispose()
    _engine = None
    _session_factory = None


async def get_session() -> AsyncGenerator[AsyncSession, None]:
    factory = get_session_factory()
    async with factory() as session:
        yield session


async def next_faq_version(session: AsyncSession, brand_id: str) -> int:
    res = await session.execute(select(func.coalesce(func.max(Faq.version), 0)).where(Faq.brand_id == brand_id))
    current = int(res.scalar_one() or 0)
    return current + 1


async def init_db() -> None:
    """Create tables if missing and seed default OSEE brand, admin, FAQs, personas & dictionary."""
    from app.auth.security import hash_password
    from app.faq.embeddings import embed_text, encode_embedding
    from app.faq.seed_osee import OSEE_DEFAULT_PERSONAS, OSEE_PRONUNCIATION_RULES, OSEE_SEED_FAQS
    from app.faq.slang import normalize_wa_query

    engine = get_engine()
    async with engine.begin() as conn:
        await conn.run_sync(Base.metadata.create_all)

    settings = get_settings()
    factory = get_session_factory()
    async with factory() as session:
        # 1. Seed default brand (OSEE)
        brand = (
            await session.execute(select(Brand).where(Brand.slug == settings.bootstrap_brand_slug))
        ).scalar_one_or_none()
        if brand is None:
            brand = Brand(
                slug=settings.bootstrap_brand_slug,
                name=settings.bootstrap_brand_name,
                default_greeting="Halo Kak",
                system_prompt_rules=(
                    "Kamu adalah CS OSEE (Express English Hub & TOEFL iBT/ITP) yang ramah, hangat, "
                    "ringkas ala WhatsApp Indonesia. Jangan pakai format esai atau pembuka robotik."
                ),
            )
            session.add(brand)
            await session.flush()

        # 2. Seed admin user
        admin = (
            await session.execute(select(User).where(User.email == settings.bootstrap_admin_email))
        ).scalar_one_or_none()
        if admin is None:
            admin = User(
                email=settings.bootstrap_admin_email,
                full_name="Admin OSEE",
                password_hash=hash_password(settings.bootstrap_admin_password),
                role="admin",
                default_brand_id=brand.id,
                is_active=True,
                token_version=1,
            )
            session.add(admin)
            await session.flush()

        # 3. Seed voice personas if empty for brand
        p_count = (
            await session.execute(
                select(func.count(VoicePersona.id)).where(VoicePersona.brand_id == brand.id)
            )
        ).scalar_one()
        if p_count == 0:
            default_provider = settings.tts_provider if settings.tts_provider in ("azure", "elevenlabs", "edge") else "edge"
            for item in OSEE_DEFAULT_PERSONAS:
                session.add(
                    VoicePersona(
                        brand_id=brand.id,
                        code=item["code"],
                        label=item["label"],
                        provider=default_provider,
                        voice_id=item["voice_id"],
                        speaking_rate=item["speaking_rate"],
                        pitch=item["pitch"],
                        badge_color_hex=item["badge_color_hex"],
                        is_active=True,
                    )
                )

        # 4. Seed pronunciation rules if empty
        r_count = (
            await session.execute(
                select(func.count(PronunciationRule.id)).where(PronunciationRule.brand_id == brand.id)
            )
        ).scalar_one()
        if r_count == 0:
            for rule in OSEE_PRONUNCIATION_RULES:
                session.add(PronunciationRule(brand_id=brand.id, **rule))

        # 5. Seed OSEE FAQs if empty
        f_count = (
            await session.execute(select(func.count(Faq.id)).where(Faq.brand_id == brand.id))
        ).scalar_one()
        if f_count == 0:
            ver = 0
            for item in OSEE_SEED_FAQS:
                ver += 1
                faq = Faq(
                    brand_id=brand.id,
                    shortcut=item["shortcut"],
                    category=item["category"],
                    title=item["title"],
                    answer_text=item["answer_text"],
                    version=ver,
                    is_deleted=False,
                    updated_by=admin.id,
                )
                session.add(faq)
                await session.flush()

                # Index title + all colloquial utterances for high-recall Indonesian search
                indexed_texts = [item["title"], *item.get("utterances", [])]
                for utt in indexed_texts:
                    norm = normalize_wa_query(utt)
                    vec = await embed_text(norm or utt.lower())
                    session.add(
                        FaqUtterance(
                            faq_id=faq.id,
                            brand_id=brand.id,
                            utterance_text=utt,
                            normalized_text=norm,
                            embedding_json=encode_embedding(vec),
                        )
                    )

        await session.commit()
