"""Add brand_ai_configs table for UI-configurable OpenRouter / LLM provider settings.

Revision ID: 002_brand_ai_config
Revises: 001_init
Create Date: 2026-12-06
"""
from __future__ import annotations

from alembic import op
import sqlalchemy as sa

revision = "002_brand_ai_config"
down_revision = "001_init"
branch_labels = None
depends_on = None


def upgrade() -> None:
    op.create_table(
        "brand_ai_configs",
        sa.Column("id", sa.String(36), primary_key=True),
        sa.Column("brand_id", sa.String(36), sa.ForeignKey("brands.id", ondelete="CASCADE"), nullable=False),
        sa.Column("provider", sa.String(32), nullable=False, server_default="openrouter"),
        sa.Column("model", sa.String(120), nullable=False, server_default=""),
        sa.Column("api_key_encrypted", sa.Text(), nullable=True),
        sa.Column("base_url", sa.String(255), nullable=True),
        sa.Column("temperature", sa.String(16), nullable=False, server_default="0.35"),
        sa.Column("updated_by", sa.String(36), sa.ForeignKey("users.id"), nullable=True),
        sa.Column("updated_at", sa.DateTime(timezone=True), nullable=False),
        sa.UniqueConstraint("brand_id", name="uq_brand_ai_config_brand"),
    )


def downgrade() -> None:
    op.drop_table("brand_ai_configs")
