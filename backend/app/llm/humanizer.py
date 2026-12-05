"""Indonesian WhatsApp tone humanizer & STT filler cleaner with strict numeric-fact preservation."""
from __future__ import annotations

import re
import time
from typing import Literal

import httpx

from app.config import get_settings

TonePreset = Literal["ramah_hangat", "santai_wa", "formal", "singkat"]

BANNED_ROBOTIC_OPENERS = (
    "tentu saja!",
    "tentu saja,",
    "berikut adalah informasi",
    "terima kasih telah menghubungi",
    "dengan senang hati saya",
    "sebagai asisten ai",
)

_FILLER_RE = re.compile(
    r"\b(?:e+h+|e+m+|h+m+|a+n+u+|apa\s+namanya|gitu\s+ya\s+kan|kayaknya\s+sih\s+eh)\b[,.]*\s*",
    re.IGNORECASE,
)
_NUMBER_RE = re.compile(r"\b\d+(?:[.,:/-]\d+)*\b")
_MULTI_SPACE_RE = re.compile(r"\s+")

TONE_INSTRUCTIONS: dict[str, str] = {
    "ramah_hangat": (
        "Gunakan gaya CS WhatsApp Indonesia yang ramah, hangat, sopan dengan sapaan 'Kak'. "
        "Maksimal 2-3 kalimat pendek, natural seperti manusia, tanpa bullet list panjang."
    ),
    "santai_wa": (
        "Gunakan gaya WhatsApp Indonesia santai tapi tetap sopan dan membantu (sapaan 'Kak'). "
        "Ringkas, mengalir alami, tidak kaku."
    ),
    "formal": (
        "Gunakan Bahasa Indonesia profesional dan sopan (sapaan 'Bapak/Ibu' atau 'Kakak'), "
        "ringkas, jelas, tanpa bertele-tele."
    ),
    "singkat": (
        "Sangat singkat, padat, langsung ke inti dalam 1-2 kalimat ramah tanpa basa-basi."
    ),
}


def clean_speech_fillers(raw_text: str) -> str:
    """Strip Indonesian verbal fillers ('ehh', 'anu', 'hmm', 'apa namanya') without altering facts."""
    cleaned = _FILLER_RE.sub("", raw_text)
    cleaned = _MULTI_SPACE_RE.sub(" ", cleaned).strip(" ,")
    if cleaned:
        cleaned = cleaned[0].upper() + cleaned[1:]
    return cleaned


def _extract_numeric_tokens(text: str) -> set[str]:
    return set(_NUMBER_RE.findall(text))


def _strip_robotic_openers(text: str) -> str:
    out = text.strip()
    low = out.lower()
    for opener in BANNED_ROBOTIC_OPENERS:
        if low.startswith(opener):
            out = out[len(opener) :].lstrip(" ,.:-!")
            low = out.lower()
    return out


def _deterministic_humanize(draft_text: str, tone: TonePreset, default_greeting: str = "Halo Kak") -> str:
    """Zero-cost, <1ms deterministic Indonesian WA rewriter that strictly preserves all numbers/dates."""
    body = clean_speech_fillers(draft_text).strip()
    if not body:
        return ""

    # Normalize common shorthand tokens cleanly without touching numeric values
    replacements = [
        (r"\barahkan\s+ke\b", "terdekat tersedia di"),
        (r"\btgl\b", "tanggal"),
        (r"\bsdh\b", "sudah"),
        (r"\budh\b", "sudah"),
        (r"\bblm\b", "belum"),
        (r"\bbs\b", "bisa"),
        (r"\bgk\b", "tidak"),
        (r"\bgak\b", "belum"),
        (r"\byang\s+tersedia\b", "yang tersedia"),
    ]
    polished = body
    for pat, rep in replacements:
        polished = re.sub(pat, rep, polished, flags=re.IGNORECASE)

    # Capitalize cleanly and ensure ending punctuation
    polished = _MULTI_SPACE_RE.sub(" ", polished).strip()
    polished_lc = polished[0].lower() + polished[1:] if len(polished) > 1 and not polished[:2].isupper() else polished
    if polished[-1] not in ".!?":
        polished_dot = polished + "."
        polished_lc_dot = polished_lc + "."
    else:
        polished_dot = polished
        polished_lc_dot = polished_lc

    has_greeting = polished.lower().startswith(("halo", "hai", "selamat", "mohon maaf", "baik"))

    if tone == "ramah_hangat":
        prefix = "" if has_greeting else f"{default_greeting}, "
        body_part = polished_dot if has_greeting else polished_lc_dot
        return f"{prefix}{body_part} Mau aku bantu proseskan sekalian Kak?"
    if tone == "santai_wa":
        prefix = "" if has_greeting else "Hai Kak, "
        body_part = polished if has_greeting else polished_lc
        return f"{prefix}{body_part} ya Kak, kabari aja kalau cocok."
    if tone == "formal":
        prefix = "" if has_greeting else "Selamat siang Kakak, izin menginformasikan bahwa "
        body_part = polished_dot if has_greeting else polished_lc_dot
        return f"{prefix}{body_part} Silakan konfirmasi jika berkenan kami bantu jadwalkan."
    # singkat
    prefix = "" if has_greeting else "Info Kak: "
    return f"{prefix}{polished_dot}"


async def _call_llm(prompt_system: str, prompt_user: str) -> str | None:
    settings = get_settings()
    provider = settings.llm_provider.lower()

    if provider == "gemini" and settings.gemini_api_key:
        url = (
            "https://generativelanguage.googleapis.com/v1beta/models/"
            f"gemini-2.5-flash-lite:generateContent?key={settings.gemini_api_key}"
        )
        async with httpx.AsyncClient(timeout=8.0) as client:
            r = await client.post(
                url,
                json={
                    "systemInstruction": {"parts": [{"text": prompt_system}]},
                    "contents": [{"role": "user", "parts": [{"text": prompt_user}]}],
                    "generationConfig": {"temperature": 0.35, "maxOutputTokens": 240},
                },
            )
            r.raise_for_status()
            return r.json()["candidates"][0]["content"]["parts"][0]["text"].strip()

    if provider == "groq" and settings.groq_api_key:
        async with httpx.AsyncClient(timeout=8.0) as client:
            r = await client.post(
                "https://api.groq.com/openai/v1/chat/completions",
                headers={"Authorization": f"Bearer {settings.groq_api_key}"},
                json={
                    "model": "llama-3.3-70b-versatile",
                    "temperature": 0.35,
                    "max_tokens": 240,
                    "messages": [
                        {"role": "system", "content": prompt_system},
                        {"role": "user", "content": prompt_user},
                    ],
                },
            )
            r.raise_for_status()
            return r.json()["choices"][0]["message"]["content"].strip()

    if provider == "openai" and settings.openai_api_key:
        async with httpx.AsyncClient(timeout=8.0) as client:
            r = await client.post(
                "https://api.openai.com/v1/chat/completions",
                headers={"Authorization": f"Bearer {settings.openai_api_key}"},
                json={
                    "model": "gpt-4o-mini",
                    "temperature": 0.35,
                    "max_tokens": 240,
                    "messages": [
                        {"role": "system", "content": prompt_system},
                        {"role": "user", "content": prompt_user},
                    ],
                },
            )
            r.raise_for_status()
            return r.json()["choices"][0]["message"]["content"].strip()

    return None


async def humanize_draft(
    draft_text: str,
    tone: TonePreset = "ramah_hangat",
    context_question: str | None = None,
    brand_rules: str = "",
    default_greeting: str = "Halo Kak",
) -> tuple[str, int, str]:
    """Rewrite CS rough notes into natural Indonesian WA copy without fabricating numbers/facts."""
    t0 = time.perf_counter()
    required_nums = _extract_numeric_tokens(draft_text)

    system_prompt = (
        f"{brand_rules}\n"
        f"{TONE_INSTRUCTIONS[tone]}\n"
        "ATURAN KETAT:\n"
        "1. DILARANG memakai pembuka robotik seperti 'Tentu saja!', 'Berikut adalah informasi...', 'Dengan senang hati'.\n"
        "2. DILARANG mengarang harga, tanggal, jam, link, atau syarat baru yang tidak ada di draf.\n"
        "3. WAJIB mempertahankan seluruh angka, tanggal, jam, dan nominal dari draf secara persis.\n"
        "4. Balas langsung dengan teks siap kirim ke WhatsApp tanpa tanda kutip."
    )
    user_prompt = f"Draf kasar CS: {draft_text}"
    if context_question:
        user_prompt = f"Pertanyaan peserta: {context_question}\n{user_prompt}"

    used_provider = "deterministic"
    candidate: str | None = None
    try:
        candidate = await _call_llm(system_prompt, user_prompt)
    except Exception:
        candidate = None

    if candidate:
        candidate = _strip_robotic_openers(candidate.strip('"\' '))
        # Anti-hallucination verification: every number/price/date from draft MUST survive
        if required_nums.issubset(_extract_numeric_tokens(candidate)):
            used_provider = get_settings().llm_provider.lower()
            ms = max(1, int((time.perf_counter() - t0) * 1000))
            return candidate, ms, used_provider

    fallback = _deterministic_humanize(draft_text, tone, default_greeting=default_greeting)
    ms = max(1, int((time.perf_counter() - t0) * 1000))
    return fallback, ms, used_provider
