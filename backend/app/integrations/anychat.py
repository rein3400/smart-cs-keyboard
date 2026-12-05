"""AnyChat.one & WhatsApp Cloud API bridge + Track 2 humanized bubble splitter & strict handover."""
from __future__ import annotations

import re
from pathlib import Path
from typing import Any

import httpx
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import get_settings
from app.models import ActiveConversation, AudioClip, utcnow

COMPLAINT_KEYWORDS = (
    "komplain",
    "kecewa",
    "parah",
    "ganti rugi",
    "penipu",
    "scam",
    "manajer",
    "manager",
    "refund",
    "lapor",
    "marah",
    "rugi",
)

NEGOTIATION_KEYWORDS = (
    "nego",
    "tawar",
    "diskon khusus",
    "kerja sama",
    "mou",
    "invoice perusahaan",
    "faktur pajak",
)


def mask_phone(raw_phone: str) -> str:
    digits = re.sub(r"\D", "", raw_phone or "")
    if len(digits) <= 6:
        return "****"
    return f"{digits[:5]}****{digits[-4:]}"


def sanitize_snippet(message: str, limit: int = 80) -> str:
    clean = re.sub(r"\s+", " ", (message or "").strip())
    return clean if len(clean) <= limit else clean[: limit - 1] + "…"


def split_into_human_bubbles(text: str, max_bubbles: int = 3) -> list[dict[str, Any]]:
    """Split an answer into 1-3 short Indonesian WA bubbles with realistic 2-5s typing delays."""
    s = re.sub(r"\s+", " ", text.strip())
    if not s:
        return []
    # Split on sentence boundaries
    sentences = [p.strip() for p in re.split(r"(?<=[.!?])\s+", s) if p.strip()]
    if len(sentences) <= 1:
        # Try splitting long single sentence gently on comma/colon if > 110 chars
        if len(s) > 110 and "," in s:
            parts = s.split(",", 1)
            sentences = [parts[0].strip() + ",", parts[1].strip()]
        else:
            sentences = [s]

    # Merge into <= max_bubbles chunks
    chunks: list[str] = []
    if len(sentences) <= max_bubbles:
        chunks = sentences
    else:
        chunks = [sentences[0], " ".join(sentences[1:-1]), sentences[-1]]

    bubbles: list[dict[str, Any]] = []
    for idx, chunk in enumerate(chunks):
        # 2s for first short bubble, 3-5s proportional to length for subsequent bubbles
        delay = 2 if idx == 0 else min(5, max(2, len(chunk) // 35 + 2))
        bubbles.append({"text": chunk, "delay_seconds": delay})
    return bubbles


def detect_handover_trigger(message: str, top_category: str | None, top_score: float) -> str | None:
    low = (message or "").lower()
    if any(k in low for k in COMPLAINT_KEYWORDS) or top_category == "komplain":
        return "complaint_or_escalation"
    if any(k in low for k in NEGOTIATION_KEYWORDS):
        return "negotiation_or_b2b"
    if top_score < 0.45:
        return "low_confidence"
    return None


async def upsert_active_conversation(
    session: AsyncSession,
    brand_id: str,
    external_conv_id: str,
    contact_name: str,
    phone: str,
    message: str,
    provider: str = "anychat",
) -> ActiveConversation:
    conv = (
        await session.execute(
            select(ActiveConversation).where(
                ActiveConversation.brand_id == brand_id,
                ActiveConversation.provider == provider,
                ActiveConversation.external_conv_id == external_conv_id,
            )
        )
    ).scalar_one_or_none()
    digits = re.sub(r"\D", "", phone or "")
    masked = mask_phone(digits)
    snippet = sanitize_snippet(message, 80)
    now = utcnow()

    if conv is None:
        conv = ActiveConversation(
            brand_id=brand_id,
            provider=provider,
            external_conv_id=external_conv_id,
            contact_name=(contact_name or "Peserta").strip()[:160],
            phone_masked=masked,
            phone_e164=digits or None,
            last_snippet=snippet,
            last_inbound_at=now,
        )
        session.add(conv)
    else:
        conv.contact_name = (contact_name or conv.contact_name).strip()[:160]
        conv.phone_masked = masked
        if digits:
            conv.phone_e164 = digits
        conv.last_snippet = snippet
        conv.last_inbound_at = now

    await session.flush()
    return conv


async def dispatch_native_voice_note(
    clip: AudioClip,
    conv: ActiveConversation,
) -> dict[str, Any]:
    """Dispatch OGG Opus audio with native voice:true flag via WA Cloud API, AnyChat API, or dry-run."""
    settings = get_settings()
    audio_public_url = f"{settings.public_base_url.rstrip('/')}/api/v1/voice/audio/{clip.id}.ogg"

    # Priority 1: Direct Meta WhatsApp Business Cloud API (verified native voice:true OGG Opus PTT!)
    if settings.wa_cloud_phone_number_id and settings.wa_cloud_access_token and conv.phone_e164:
        base = f"https://graph.facebook.com/v21.0/{settings.wa_cloud_phone_number_id}"
        auth_h = {"Authorization": f"Bearer {settings.wa_cloud_access_token}"}
        async with httpx.AsyncClient(timeout=20.0) as client:
            # Step 1: Upload OGG Opus binary to Meta media endpoint
            up = await client.post(
                f"{base}/media",
                headers=auth_h,
                data={"messaging_product": "whatsapp", "type": "audio/ogg"},
                files={"file": ("voice_note.ogg", Path(clip.file_path).read_bytes(), "audio/ogg")},
            )
            up.raise_for_status()
            media_id = up.json()["id"]

            # Step 2: Send audio message with voice:true (renders as green WhatsApp Voice Note waveform)
            msg = await client.post(
                f"{base}/messages",
                headers={**auth_h, "Content-Type": "application/json"},
                json={
                    "messaging_product": "whatsapp",
                    "recipient_type": "individual",
                    "to": conv.phone_e164,
                    "type": "audio",
                    "audio": {"id": media_id, "voice": True},
                },
            )
            msg.raise_for_status()
            msg_id = (msg.json().get("messages") or [{}])[0].get("id", "")
            return {
                "status": "sent",
                "channel": "wa_cloud_api",
                "voice_flag": True,
                "provider_message_id": msg_id,
                "audio_url": audio_public_url,
            }

    # Priority 2: AnyChat.one configured outbound API endpoint
    if settings.anychat_api_base_url and settings.anychat_api_key:
        url = f"{settings.anychat_api_base_url.rstrip('/')}/conversations/{conv.external_conv_id}/messages"
        async with httpx.AsyncClient(timeout=20.0) as client:
            resp = await client.post(
                url,
                headers={
                    "Authorization": f"Bearer {settings.anychat_api_key}",
                    "Content-Type": "application/json",
                },
                json={
                    "type": "audio",
                    "voice": True,
                    "mime_type": "audio/ogg",
                    "audio_url": audio_public_url,
                },
            )
            resp.raise_for_status()
            data = resp.json() if resp.content else {}
            return {
                "status": "sent",
                "channel": "anychat_api",
                "voice_flag": True,
                "provider_message_id": str(data.get("id", "")),
                "audio_url": audio_public_url,
            }

    # Mode Dry-Run: Local / staging without live WA/AnyChat credentials configured yet
    return {
        "status": "queued_dry_run",
        "channel": "dry_run",
        "voice_flag": True,
        "provider_message_id": f"dryrun_{clip.id[:8]}",
        "audio_url": audio_public_url,
        "note": "Configure WA_CLOUD_* or ANYCHAT_API_* env vars for live WhatsApp native voice dispatch.",
    }
