"""Initial schema for Smart CS AI Keyboard (PostgreSQL 17 pgvector + pg_trgm & SQLite compatible).

Revision ID: 001_init
Revises:
Create Date: 2026-12-05
"""
from __future__ import annotations

from alembic import op
import sqlalchemy as sa

revision = "001_init"
down_revision = None
branch_labels = None
depends_on = None


def upgrade() -> None:
    bind = op.get_bind()
    is_pg = bind.dialect.name == "postgresql"
    if is_pg:
        op.execute("CREATE EXTENSION IF NOT EXISTS vector")
        op.execute("CREATE EXTENSION IF NOT EXISTS pg_trgm")
        op.execute("CREATE EXTENSION IF NOT EXISTS pgcrypto")

    op.create_table(
        "brands",
        sa.Column("id", sa.String(36), primary_key=True),
        sa.Column("slug", sa.String(64), nullable=False, unique=True),
        sa.Column("name", sa.String(160), nullable=False),
        sa.Column("default_greeting", sa.String(80), nullable=False, server_default="Halo Kak"),
        sa.Column("system_prompt_rules", sa.Text(), nullable=False, server_default=""),
        sa.Column("created_at", sa.DateTime(timezone=True), nullable=False),
    )

    op.create_table(
        "users",
        sa.Column("id", sa.String(36), primary_key=True),
        sa.Column("email", sa.String(255), nullable=False, unique=True),
        sa.Column("full_name", sa.String(160), nullable=False),
        sa.Column("password_hash", sa.String(255), nullable=False),
        sa.Column("role", sa.String(16), nullable=False),
        sa.Column("default_brand_id", sa.String(36), sa.ForeignKey("brands.id"), nullable=False),
        sa.Column("is_active", sa.Boolean(), nullable=False, server_default=sa.true()),
        sa.Column("token_version", sa.Integer(), nullable=False, server_default="1"),
        sa.Column("created_at", sa.DateTime(timezone=True), nullable=False),
    )

    op.create_table(
        "faqs",
        sa.Column("id", sa.String(36), primary_key=True),
        sa.Column("brand_id", sa.String(36), sa.ForeignKey("brands.id", ondelete="CASCADE"), nullable=False),
        sa.Column("shortcut", sa.String(80), nullable=False),
        sa.Column("category", sa.String(40), nullable=False),
        sa.Column("title", sa.String(200), nullable=False),
        sa.Column("answer_text", sa.Text(), nullable=False),
        sa.Column("tts_override", sa.Text(), nullable=True),
        sa.Column("version", sa.BigInteger(), nullable=False, server_default="1"),
        sa.Column("is_deleted", sa.Boolean(), nullable=False, server_default=sa.false()),
        sa.Column("updated_by", sa.String(36), sa.ForeignKey("users.id"), nullable=True),
        sa.Column("updated_at", sa.DateTime(timezone=True), nullable=False),
        sa.UniqueConstraint("brand_id", "shortcut", name="uq_faqs_brand_shortcut"),
    )

    op.create_table(
        "faq_utterances",
        sa.Column("id", sa.String(36), primary_key=True),
        sa.Column("faq_id", sa.String(36), sa.ForeignKey("faqs.id", ondelete="CASCADE"), nullable=False),
        sa.Column("brand_id", sa.String(36), sa.ForeignKey("brands.id", ondelete="CASCADE"), nullable=False),
        sa.Column("utterance_text", sa.Text(), nullable=False),
        sa.Column("normalized_text", sa.Text(), nullable=False),
        sa.Column("embedding_json", sa.Text(), nullable=False),
    )
    op.create_index("idx_utterances_brand", "faq_utterances", ["brand_id"])
    if is_pg:
        op.execute("ALTER TABLE faq_utterances ADD COLUMN embedding vector(768)")
        op.execute(
            "CREATE INDEX idx_utterances_trgm ON faq_utterances USING gin (normalized_text gin_trgm_ops)"
        )
        op.execute(
            "CREATE INDEX idx_utterances_vec ON faq_utterances USING hnsw (embedding vector_cosine_ops)"
        )

    op.create_table(
        "voice_personas",
        sa.Column("id", sa.String(36), primary_key=True),
        sa.Column("brand_id", sa.String(36), sa.ForeignKey("brands.id", ondelete="CASCADE"), nullable=False),
        sa.Column("code", sa.String(64), nullable=False),
        sa.Column("label", sa.String(80), nullable=False),
        sa.Column("provider", sa.String(32), nullable=False),
        sa.Column("voice_id", sa.String(120), nullable=False),
        sa.Column("speaking_rate", sa.String(16), nullable=False, server_default="+3%"),
        sa.Column("pitch", sa.String(16), nullable=False, server_default="+0Hz"),
        sa.Column("badge_color_hex", sa.String(16), nullable=False, server_default="#EC4899"),
        sa.Column("is_active", sa.Boolean(), nullable=False, server_default=sa.true()),
        sa.UniqueConstraint("brand_id", "code", name="uq_persona_brand_code"),
    )

    op.create_table(
        "pronunciation_rules",
        sa.Column("id", sa.String(36), primary_key=True),
        sa.Column("brand_id", sa.String(36), sa.ForeignKey("brands.id", ondelete="CASCADE"), nullable=False),
        sa.Column("source_term", sa.String(120), nullable=False),
        sa.Column("spoken_form", sa.String(200), nullable=False),
        sa.Column("is_regex", sa.Boolean(), nullable=False, server_default=sa.false()),
        sa.Column("priority", sa.Integer(), nullable=False, server_default="100"),
    )

    op.create_table(
        "audio_clips",
        sa.Column("id", sa.String(36), primary_key=True),
        sa.Column("brand_id", sa.String(36), sa.ForeignKey("brands.id", ondelete="CASCADE"), nullable=False),
        sa.Column("created_by", sa.String(36), sa.ForeignKey("users.id"), nullable=True),
        sa.Column("cache_key", sa.String(128), nullable=True),
        sa.Column("file_path", sa.Text(), nullable=False),
        sa.Column("duration_ms", sa.Integer(), nullable=False),
        sa.Column("transcript", sa.Text(), nullable=True),
        sa.Column("expires_at", sa.DateTime(timezone=True), nullable=False),
    )
    op.create_index("idx_audio_cache_key", "audio_clips", ["cache_key"])
    op.create_index("idx_audio_expires", "audio_clips", ["expires_at"])

    op.create_table(
        "active_conversations",
        sa.Column("id", sa.String(36), primary_key=True),
        sa.Column("brand_id", sa.String(36), sa.ForeignKey("brands.id", ondelete="CASCADE"), nullable=False),
        sa.Column("provider", sa.String(32), nullable=False, server_default="anychat"),
        sa.Column("external_conv_id", sa.String(160), nullable=False),
        sa.Column("contact_name", sa.String(160), nullable=False),
        sa.Column("phone_masked", sa.String(40), nullable=False),
        sa.Column("phone_e164", sa.String(32), nullable=True),
        sa.Column("last_snippet", sa.String(120), nullable=False),
        sa.Column("last_inbound_at", sa.DateTime(timezone=True), nullable=False),
        sa.UniqueConstraint("brand_id", "provider", "external_conv_id", name="uq_active_conv"),
    )

    op.create_table(
        "usage_events",
        sa.Column("id", sa.Integer(), primary_key=True, autoincrement=True),
        sa.Column("brand_id", sa.String(36), nullable=False),
        sa.Column("user_id", sa.String(36), nullable=True),
        sa.Column("event_type", sa.String(40), nullable=False),
        sa.Column("faq_id", sa.String(36), nullable=True),
        sa.Column("provider", sa.String(40), nullable=True),
        sa.Column("chars_or_secs", sa.Integer(), nullable=False, server_default="0"),
        sa.Column("latency_ms", sa.Integer(), nullable=False, server_default="0"),
        sa.Column("created_at", sa.DateTime(timezone=True), nullable=False),
    )


def downgrade() -> None:
    for tbl in (
        "usage_events",
        "active_conversations",
        "audio_clips",
        "pronunciation_rules",
        "voice_personas",
        "faq_utterances",
        "faqs",
        "users",
        "brands",
    ):
        op.drop_table(tbl)
