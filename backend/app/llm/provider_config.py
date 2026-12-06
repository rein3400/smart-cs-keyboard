"""UI-configurable AI provider settings (OpenRouter-first) with zero-dep authenticated encryption
and live OpenRouter model catalog discovery (no silent hardcoded default model)."""
from __future__ import annotations

import base64
import hashlib
import hmac
import os
import struct
import time
from dataclasses import dataclass
from typing import Literal, Optional

import httpx
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.config import get_settings
from app.models import Brand, BrandAiConfig, utcnow

LlmProviderType = Literal["openrouter", "gemini", "groq", "openai", "deterministic"]
VALID_LLM_PROVIDERS: tuple[str, ...] = ("openrouter", "gemini", "groq", "openai", "deterministic")

OPENROUTER_DEFAULT_BASE_URL = "https://openrouter.ai/api/v1/chat/completions"
OPENROUTER_MODELS_URL = "https://openrouter.ai/api/v1/models"
_MODELS_CACHE_TTL_SECS = 600.0


@dataclass(frozen=True)
class OpenRouterModelInfo:
    id: str
    name: str
    context_length: int
    prompt_price_per_m: str
    completion_price_per_m: str
    is_free: bool


_openrouter_models_cache: tuple[float, list[OpenRouterModelInfo]] | None = None


def clear_openrouter_models_cache() -> None:
    global _openrouter_models_cache
    _openrouter_models_cache = None


def _format_price_per_m(raw_val: object) -> tuple[float, str]:
    try:
        per_token = float(str(raw_val or "0").strip())
    except Exception:
        return 0.0, "0"
    if per_token <= 0.0:
        return 0.0, "FREE"
    per_m = per_token * 1_000_000.0
    if per_m < 0.01:
        return per_m, f"${per_m:.4f}/1M"
    if per_m < 1.0:
        return per_m, f"${per_m:.2f}/1M"
    return per_m, f"${per_m:.2f}/1M"


async def fetch_openrouter_models(
    api_key: str = "",
    q: str = "",
    free_only: bool = False,
    limit: int = 80,
    force_refresh: bool = False,
) -> tuple[list[OpenRouterModelInfo], Optional[str]]:
    """Fetch & cache the live OpenRouter model catalog so admins pick any model themselves via UI."""
    global _openrouter_models_cache
    now = time.monotonic()
    models: list[OpenRouterModelInfo] = []
    err: Optional[str] = None

    if not force_refresh and _openrouter_models_cache is not None:
        cached_at, cached_items = _openrouter_models_cache
        if (now - cached_at) <= _MODELS_CACHE_TTL_SECS:
            models = cached_items

    if not models:
        headers = {"Accept": "application/json"}
        if api_key.strip():
            headers["Authorization"] = f"Bearer {api_key.strip()}"
        try:
            async with httpx.AsyncClient(timeout=10.0) as client:
                r = await client.get(OPENROUTER_MODELS_URL, headers=headers)
                r.raise_for_status()
                raw_list = r.json().get("data") or []
            parsed: list[OpenRouterModelInfo] = []
            for item in raw_list:
                if not isinstance(item, dict):
                    continue
                mid = str(item.get("id") or "").strip()
                if not mid:
                    continue
                name = str(item.get("name") or mid).strip()
                ctx = int(item.get("context_length") or 0)
                pricing = item.get("pricing") if isinstance(item.get("pricing"), dict) else {}
                p_num, p_fmt = _format_price_per_m(pricing.get("prompt"))
                c_num, c_fmt = _format_price_per_m(pricing.get("completion"))
                is_free = mid.endswith(":free") or (p_num == 0.0 and c_num == 0.0)
                parsed.append(
                    OpenRouterModelInfo(
                        id=mid,
                        name=name,
                        context_length=ctx,
                        prompt_price_per_m="FREE" if is_free else p_fmt,
                        completion_price_per_m="FREE" if is_free else c_fmt,
                        is_free=is_free,
                    )
                )
            parsed.sort(key=lambda m: (0 if m.is_free else 1, m.id.lower()))
            models = parsed
            _openrouter_models_cache = (now, parsed)
        except Exception as exc:
            err = f"Gagal memuat daftar model OpenRouter ({type(exc).__name__}: {str(exc)[:100]}). Kamu tetap bisa ketik slug model manual."

    query = (q or "").strip().lower()
    filtered = models
    if free_only:
        filtered = [m for m in filtered if m.is_free]
    if query:
        terms = [t for t in query.split() if t]
        filtered = [
            m
            for m in filtered
            if all(t in m.id.lower() or t in m.name.lower() for t in terms)
        ]

    return filtered[: max(1, min(limit, 200))], err


@dataclass(frozen=True)
class RuntimeLlmConfig:
    provider: str
    model: str
    api_key: str
    base_url: str
    temperature: float
    from_db: bool = False


def _derive_subkeys(secret: str) -> tuple[bytes, bytes]:
    raw = (secret or "fallback").encode("utf-8")
    enc_key = hmac.new(raw, b"smartcs-ai-key-enc-v1", hashlib.sha256).digest()
    mac_key = hmac.new(raw, b"smartcs-ai-key-mac-v1", hashlib.sha256).digest()
    return enc_key, mac_key


def _keystream(enc_key: bytes, nonce: bytes, length: int) -> bytes:
    out = bytearray()
    counter = 0
    while len(out) < length:
        block = hmac.new(enc_key, nonce + struct.pack(">I", counter), hashlib.sha256).digest()
        out.extend(block)
        counter += 1
    return bytes(out[:length])


def encrypt_secret(plaintext: str) -> str:
    """Encrypt an API key using Encrypt-then-MAC (HMAC-SHA256 CTR + HMAC-SHA256 tag)."""
    clean = (plaintext or "").strip()
    if not clean:
        return ""
    enc_key, mac_key = _derive_subkeys(get_settings().secret_key)
    nonce = os.urandom(16)
    pt_bytes = clean.encode("utf-8")
    ks = _keystream(enc_key, nonce, len(pt_bytes))
    ct = bytes(a ^ b for a, b in zip(pt_bytes, ks))
    tag = hmac.new(mac_key, b"enc1" + nonce + ct, hashlib.sha256).digest()
    payload = base64.urlsafe_b64encode(nonce + tag + ct).decode("ascii")
    return f"enc1:{payload}"


def decrypt_secret(ciphertext: Optional[str]) -> str:
    """Verify MAC and decrypt stored API key; returns empty string if invalid/corrupted."""
    if not ciphertext or not ciphertext.startswith("enc1:"):
        return ""
    try:
        blob = base64.urlsafe_b64decode(ciphertext[5:].encode("ascii"))
        if len(blob) < 48:
            return ""
        nonce, tag, ct = blob[:16], blob[16:48], blob[48:]
        enc_key, mac_key = _derive_subkeys(get_settings().secret_key)
        expected_tag = hmac.new(mac_key, b"enc1" + nonce + ct, hashlib.sha256).digest()
        if not hmac.compare_digest(tag, expected_tag):
            return ""
        ks = _keystream(enc_key, nonce, len(ct))
        return bytes(a ^ b for a, b in zip(ct, ks)).decode("utf-8")
    except Exception:
        return ""


def mask_api_key(plaintext: str) -> str:
    clean = (plaintext or "").strip()
    if not clean:
        return ""
    if len(clean) <= 10:
        return clean[:2] + "••••" + clean[-2:]
    prefix = "sk-or-" if clean.startswith("sk-or-") else clean[:6]
    return f"{prefix}••••••••{clean[-4:]}"


def _env_key_for_provider(provider: str) -> str:
    s = get_settings()
    if provider == "openrouter":
        return (s.openrouter_api_key or "").strip()
    if provider == "gemini":
        return (s.gemini_api_key or "").strip()
    if provider == "groq":
        return (s.groq_api_key or "").strip()
    if provider == "openai":
        return (s.openai_api_key or "").strip()
    return ""


def _parse_temp(raw: Optional[str]) -> float:
    try:
        val = float((raw or "0.35").strip())
        return max(0.0, min(1.2, val))
    except Exception:
        return 0.35


async def resolve_runtime_llm_config(session: AsyncSession, brand_id: str) -> RuntimeLlmConfig:
    """Resolve effective LLM configuration: DB UI config overrides environment variables."""
    settings = get_settings()
    row = (
        await session.execute(select(BrandAiConfig).where(BrandAiConfig.brand_id == brand_id))
    ).scalar_one_or_none()

    if row is not None:
        provider = (row.provider or "deterministic").strip().lower()
        if provider not in VALID_LLM_PROVIDERS:
            provider = "deterministic"
        model = (row.model or "").strip()
        db_key = decrypt_secret(row.api_key_encrypted)
        effective_key = db_key or _env_key_for_provider(provider)
        base_url = (row.base_url or "").strip() or (
            OPENROUTER_DEFAULT_BASE_URL if provider == "openrouter" else ""
        )
        return RuntimeLlmConfig(
            provider=provider,
            model=model,
            api_key=effective_key,
            base_url=base_url,
            temperature=_parse_temp(row.temperature),
            from_db=True,
        )

    env_provider = (settings.llm_provider or "deterministic").strip().lower()
    if env_provider not in VALID_LLM_PROVIDERS:
        env_provider = "deterministic"
    env_model = (settings.openrouter_model or "").strip() if env_provider == "openrouter" else ""
    return RuntimeLlmConfig(
        provider=env_provider,
        model=env_model,
        api_key=_env_key_for_provider(env_provider),
        base_url=OPENROUTER_DEFAULT_BASE_URL if env_provider == "openrouter" else "",
        temperature=0.35,
        from_db=False,
    )


async def upsert_brand_ai_config(
    session: AsyncSession,
    brand_id: str,
    updated_by: str,
    provider: str,
    model: Optional[str] = None,
    api_key: Optional[str] = None,
    clear_api_key: bool = False,
    base_url: Optional[str] = None,
    temperature: Optional[str] = None,
    default_greeting: Optional[str] = None,
    system_prompt_rules: Optional[str] = None,
) -> tuple[BrandAiConfig, Brand]:
    norm_provider = (provider or "openrouter").strip().lower()
    if norm_provider not in VALID_LLM_PROVIDERS:
        norm_provider = "openrouter"

    norm_model = (model or "").strip()
    if norm_provider != "deterministic" and not norm_model:
        raise ValueError("MODEL_REQUIRED")
    if norm_provider == "deterministic":
        norm_model = ""

    norm_temp = f"{_parse_temp(temperature):.2f}" if temperature is not None else "0.35"
    norm_base = (base_url or "").strip() or None

    row = (
        await session.execute(select(BrandAiConfig).where(BrandAiConfig.brand_id == brand_id))
    ).scalar_one_or_none()
    if row is None:
        row = BrandAiConfig(
            brand_id=brand_id,
            provider=norm_provider,
            model=norm_model,
            api_key_encrypted=encrypt_secret(api_key) if (api_key and api_key.strip() and not clear_api_key) else None,
            base_url=norm_base,
            temperature=norm_temp,
            updated_by=updated_by,
            updated_at=utcnow(),
        )
        session.add(row)
    else:
        row.provider = norm_provider
        row.model = norm_model
        if clear_api_key:
            row.api_key_encrypted = None
        elif api_key is not None and api_key.strip():
            row.api_key_encrypted = encrypt_secret(api_key)
        if base_url is not None:
            row.base_url = norm_base
        if temperature is not None:
            row.temperature = norm_temp
        row.updated_by = updated_by
        row.updated_at = utcnow()

    brand = (await session.execute(select(Brand).where(Brand.id == brand_id))).scalar_one()
    if default_greeting is not None and default_greeting.strip():
        brand.default_greeting = default_greeting.strip()[:80]
    if system_prompt_rules is not None:
        brand.system_prompt_rules = system_prompt_rules.strip()

    await session.commit()
    await session.refresh(row)
    await session.refresh(brand)
    return row, brand
