from __future__ import annotations

import uuid
from datetime import datetime, timezone
from typing import Optional

from sqlalchemy import (
    BigInteger,
    Boolean,
    DateTime,
    ForeignKey,
    Index,
    Integer,
    String,
    Text,
    UniqueConstraint,
)
from sqlalchemy.orm import DeclarativeBase, Mapped, mapped_column, relationship


def utcnow() -> datetime:
    return datetime.now(timezone.utc)


def new_uuid() -> str:
    return str(uuid.uuid4())


class Base(DeclarativeBase):
    pass


class Brand(Base):
    __tablename__ = "brands"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=new_uuid)
    slug: Mapped[str] = mapped_column(String(64), unique=True, nullable=False)
    name: Mapped[str] = mapped_column(String(160), nullable=False)
    default_greeting: Mapped[str] = mapped_column(String(80), nullable=False, default="Halo Kak")
    system_prompt_rules: Mapped[str] = mapped_column(Text, nullable=False, default="")
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False, default=utcnow)


class BrandAiConfig(Base):
    __tablename__ = "brand_ai_configs"
    __table_args__ = (UniqueConstraint("brand_id", name="uq_brand_ai_config_brand"),)

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=new_uuid)
    brand_id: Mapped[str] = mapped_column(String(36), ForeignKey("brands.id", ondelete="CASCADE"), nullable=False)
    provider: Mapped[str] = mapped_column(String(32), nullable=False, default="openrouter")
    model: Mapped[str] = mapped_column(String(120), nullable=False, default="")
    api_key_encrypted: Mapped[Optional[str]] = mapped_column(Text, nullable=True)
    base_url: Mapped[Optional[str]] = mapped_column(String(255), nullable=True)
    temperature: Mapped[str] = mapped_column(String(16), nullable=False, default="0.35")
    updated_by: Mapped[Optional[str]] = mapped_column(String(36), ForeignKey("users.id"), nullable=True)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False, default=utcnow)


class User(Base):
    __tablename__ = "users"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=new_uuid)
    email: Mapped[str] = mapped_column(String(255), unique=True, nullable=False)
    full_name: Mapped[str] = mapped_column(String(160), nullable=False)
    password_hash: Mapped[str] = mapped_column(String(255), nullable=False)
    role: Mapped[str] = mapped_column(String(16), nullable=False, default="cs")
    default_brand_id: Mapped[str] = mapped_column(String(36), ForeignKey("brands.id"), nullable=False)
    is_active: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
    token_version: Mapped[int] = mapped_column(Integer, nullable=False, default=1)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False, default=utcnow)

    brand: Mapped[Brand] = relationship("Brand")


class Faq(Base):
    __tablename__ = "faqs"
    __table_args__ = (UniqueConstraint("brand_id", "shortcut", name="uq_faqs_brand_shortcut"),)

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=new_uuid)
    brand_id: Mapped[str] = mapped_column(String(36), ForeignKey("brands.id", ondelete="CASCADE"), nullable=False)
    shortcut: Mapped[str] = mapped_column(String(80), nullable=False)
    category: Mapped[str] = mapped_column(String(40), nullable=False)
    title: Mapped[str] = mapped_column(String(200), nullable=False)
    answer_text: Mapped[str] = mapped_column(Text, nullable=False)
    tts_override: Mapped[Optional[str]] = mapped_column(Text, nullable=True)
    version: Mapped[int] = mapped_column(BigInteger, nullable=False, default=1)
    is_deleted: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)
    updated_by: Mapped[Optional[str]] = mapped_column(String(36), ForeignKey("users.id"), nullable=True)
    updated_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False, default=utcnow)

    utterances: Mapped[list[FaqUtterance]] = relationship(
        "FaqUtterance", back_populates="faq", cascade="all, delete-orphan"
    )


class FaqUtterance(Base):
    __tablename__ = "faq_utterances"
    __table_args__ = (Index("idx_utterances_brand", "brand_id"),)

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=new_uuid)
    faq_id: Mapped[str] = mapped_column(String(36), ForeignKey("faqs.id", ondelete="CASCADE"), nullable=False)
    brand_id: Mapped[str] = mapped_column(String(36), ForeignKey("brands.id", ondelete="CASCADE"), nullable=False)
    utterance_text: Mapped[str] = mapped_column(Text, nullable=False)
    normalized_text: Mapped[str] = mapped_column(Text, nullable=False)
    embedding_json: Mapped[str] = mapped_column(Text, nullable=False)

    faq: Mapped[Faq] = relationship("Faq", back_populates="utterances")


class VoicePersona(Base):
    __tablename__ = "voice_personas"
    __table_args__ = (UniqueConstraint("brand_id", "code", name="uq_persona_brand_code"),)

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=new_uuid)
    brand_id: Mapped[str] = mapped_column(String(36), ForeignKey("brands.id", ondelete="CASCADE"), nullable=False)
    code: Mapped[str] = mapped_column(String(64), nullable=False)
    label: Mapped[str] = mapped_column(String(80), nullable=False)
    provider: Mapped[str] = mapped_column(String(32), nullable=False, default="edge")
    voice_id: Mapped[str] = mapped_column(String(120), nullable=False)
    speaking_rate: Mapped[str] = mapped_column(String(16), nullable=False, default="+3%")
    pitch: Mapped[str] = mapped_column(String(16), nullable=False, default="+0Hz")
    badge_color_hex: Mapped[str] = mapped_column(String(16), nullable=False, default="#EC4899")
    is_active: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)


class PronunciationRule(Base):
    __tablename__ = "pronunciation_rules"

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=new_uuid)
    brand_id: Mapped[str] = mapped_column(String(36), ForeignKey("brands.id", ondelete="CASCADE"), nullable=False)
    source_term: Mapped[str] = mapped_column(String(120), nullable=False)
    spoken_form: Mapped[str] = mapped_column(String(200), nullable=False)
    is_regex: Mapped[bool] = mapped_column(Boolean, nullable=False, default=False)
    priority: Mapped[int] = mapped_column(Integer, nullable=False, default=100)


class AudioClip(Base):
    __tablename__ = "audio_clips"
    __table_args__ = (
        Index("idx_audio_cache_key", "cache_key"),
        Index("idx_audio_expires", "expires_at"),
    )

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=new_uuid)
    brand_id: Mapped[str] = mapped_column(String(36), ForeignKey("brands.id", ondelete="CASCADE"), nullable=False)
    created_by: Mapped[Optional[str]] = mapped_column(String(36), ForeignKey("users.id"), nullable=True)
    cache_key: Mapped[Optional[str]] = mapped_column(String(128), nullable=True)
    file_path: Mapped[str] = mapped_column(Text, nullable=False)
    duration_ms: Mapped[int] = mapped_column(Integer, nullable=False)
    transcript: Mapped[Optional[str]] = mapped_column(Text, nullable=True)
    expires_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False)


class ActiveConversation(Base):
    __tablename__ = "active_conversations"
    __table_args__ = (UniqueConstraint("brand_id", "provider", "external_conv_id", name="uq_active_conv"),)

    id: Mapped[str] = mapped_column(String(36), primary_key=True, default=new_uuid)
    brand_id: Mapped[str] = mapped_column(String(36), ForeignKey("brands.id", ondelete="CASCADE"), nullable=False)
    provider: Mapped[str] = mapped_column(String(32), nullable=False, default="anychat")
    external_conv_id: Mapped[str] = mapped_column(String(160), nullable=False)
    contact_name: Mapped[str] = mapped_column(String(160), nullable=False)
    phone_masked: Mapped[str] = mapped_column(String(40), nullable=False)
    phone_e164: Mapped[Optional[str]] = mapped_column(String(32), nullable=True)
    last_snippet: Mapped[str] = mapped_column(String(120), nullable=False)
    last_inbound_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False, default=utcnow)


class UsageEvent(Base):
    __tablename__ = "usage_events"

    id: Mapped[int] = mapped_column(Integer, primary_key=True, autoincrement=True)
    brand_id: Mapped[str] = mapped_column(String(36), nullable=False)
    user_id: Mapped[Optional[str]] = mapped_column(String(36), nullable=True)
    event_type: Mapped[str] = mapped_column(String(40), nullable=False)
    faq_id: Mapped[Optional[str]] = mapped_column(String(36), nullable=True)
    provider: Mapped[Optional[str]] = mapped_column(String(40), nullable=True)
    chars_or_secs: Mapped[int] = mapped_column(Integer, nullable=False, default=0)
    latency_ms: Mapped[int] = mapped_column(Integer, nullable=False, default=0)
    created_at: Mapped[datetime] = mapped_column(DateTime(timezone=True), nullable=False, default=utcnow)
