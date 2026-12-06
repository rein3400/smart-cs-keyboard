"""Grounded AI Reply Suggestion engine for CS WhatsApp/AnyChat conversations.

Reads recent customer/CS chat turns (in-memory only, Zero-PII) + optional CS shorthand draft,
grounds facts in top hybrid-recalled FAQs, and returns 3 distinct ready-to-send Indonesian
CS replies with strict anti-hallucination numeric verification.
"""
from __future__ import annotations

import json
import re
import time
from dataclasses import dataclass
from typing import Literal, Optional

from sqlalchemy.ext.asyncio import AsyncSession

from app.faq.search import RecallCandidate, recall_faqs
from app.integrations.anychat import detect_handover_trigger
from app.llm.humanizer import (
    _call_llm,
    _deterministic_humanize,
    _extract_numeric_tokens,
    _strip_robotic_openers,
)
from app.llm.provider_config import RuntimeLlmConfig, resolve_runtime_llm_config

SuggestStyle = Literal["utama", "singkat", "follow_up"]

_GREETING_RE = re.compile(
    r"^\s*(?:halo+|hallo+|hai+|hi+|permisi|assalamualaikum|assalamu'alaikum|"
    r"selamat\s+(?:pagi|siang|sore|malam)|pagi+|siang+|sore+|malam+|min|kak|admin)[!?,.\s]*$",
    re.IGNORECASE,
)
_PAYMENT_SENT_RE = re.compile(
    r"\b(?:sudah|udh|udah|sdh|barusan)\s+(?:tf|transfer|bayar|trf|lunas|kirim\s+bukti)\b|"
    r"\b(?:bukti\s+(?:tf|transfer|bayar)|sudah\s+saya\s+bayar)\b",
    re.IGNORECASE,
)
_THANKS_RE = re.compile(
    r"^\s*(?:makasih+|terima\s*kasih+|thanks+|thx|tq|oke+|ok+|baik+|siap+|noted|mantap)[!?,.\s\w]{0,25}$",
    re.IGNORECASE,
)
_SENTENCE_SPLIT_RE = re.compile(r"(?<=[.!?])\s+")
_JSON_BLOCK_RE = re.compile(r"\{[\s\S]*\}")


@dataclass(frozen=True)
class ChatTurn:
    role: Literal["customer", "cs"]
    text: str


@dataclass(frozen=True)
class SuggestedReply:
    style: SuggestStyle
    label: str
    text: str
    faq_id: Optional[str] = None


@dataclass(frozen=True)
class SuggestResult:
    suggestions: list[SuggestedReply]
    matched_faqs: list[RecallCandidate]
    handover_flag: bool
    handover_reason: Optional[str]
    provider: str
    latency_ms: int
    model: Optional[str] = None
    llm_error: Optional[str] = None


def _extract_customer_focus(messages: list[ChatTurn]) -> tuple[str, str]:
    """Return (latest_customer_msg, combined_recent_customer_context)."""
    customer_msgs = [m.text.strip() for m in messages if m.role == "customer" and m.text.strip()]
    if not customer_msgs:
        fallback = messages[-1].text.strip() if messages else ""
        return fallback, fallback
    latest = customer_msgs[-1]
    # Combine up to 2 trailing customer messages (handles split WA bubbles like "min" + "biaya itp brp?")
    trailing: list[str] = []
    for m in reversed(messages):
        if m.role == "customer" and m.text.strip():
            trailing.append(m.text.strip())
            if len(trailing) >= 2:
                break
        elif trailing:
            break
    trailing.reverse()
    combined = " ".join(trailing) if trailing else latest
    return latest, combined


def _first_sentence(text: str, max_len: int = 165) -> str:
    clean = re.sub(r"\s+", " ", (text or "").strip())
    if not clean:
        return ""
    parts = [p.strip() for p in _SENTENCE_SPLIT_RE.split(clean) if p.strip()]
    first = parts[0] if parts else clean
    if len(first) <= max_len:
        return first
    clipped = first[: max_len - 1].rsplit(" ", 1)[0].rstrip(",;:")
    return clipped + "."


def _shorten_answer(answer: str) -> str:
    """Create a genuinely shorter, punchy WA reply preserving all numbers/facts."""
    s = _first_sentence(answer, max_len=175)
    # Strip redundant opener if short variant still reads naturally
    s_no_greet = re.sub(r"^(?:Halo|Hai|Selamat\s+\w+)\s+Kak[,!.\s]+", "", s, flags=re.IGNORECASE).strip()
    if s_no_greet and len(s_no_greet) >= 18:
        s_no_greet = s_no_greet[0].upper() + s_no_greet[1:]
        if not s_no_greet.lower().endswith(("kak.", "kak!", "kak?", "kak")):
            s_no_greet = s_no_greet.rstrip(".") + " ya Kak."
        return s_no_greet
    return s


def _category_follow_up(category: str, top_faq: RecallCandidate, second_faq: Optional[RecallCandidate]) -> str:
    cat = (category or "").lower()
    if cat == "pembayaran":
        return (
            "Kalau Kakak mau langsung daftar, boleh infokan rencana tanggal tesnya ya "
            "biar aku bantu kirim link pendaftaran & panduan bayar VA/QRIS-nya."
        )
    if cat == "jadwal":
        return (
            "Kakak paling nyaman ikut sesi pagi atau siang, dan di hari apa? "
            "Biar langsung aku cek ketersediaan slot & bantu daftarkan ya Kak."
        )
    if cat == "pendaftaran":
        return (
            "Kalau sudah siap daftar, boleh kirim jenis tes yang dipilih (TOEFL ITP / iBT / Kursus) "
            "supaya aku pandu langkahnya sampai selesai ya Kak."
        )
    if cat == "teknis":
        return (
            "Boleh kirim screenshot kendalanya atau infokan perangkat yang dipakai ya Kak, "
            "biar tim teknis kami bantu cek secepatnya."
        )
    if second_faq is not None and second_faq.score >= 0.45:
        return f"Sebagai tambahan info, {_shorten_answer(second_faq.answer_text)} Mau sekalian dibantu daftar Kak?"
    return (
        f"Mau sekalian aku bantu proseskan untuk {top_faq.title.lower()} atau ada bagian lain "
        "yang masih ingin Kakak tanyakan?"
    )


def _has_ungrounded_numbers(candidate_text: str, allowed_numbers: set[str]) -> bool:
    """Reject LLM hallucination if it invents any numeric value not present in grounded facts."""
    cand_nums = _extract_numeric_tokens(candidate_text)
    return not cand_nums.issubset(allowed_numbers)


def _ensure_distinct_3(items: list[SuggestedReply]) -> list[SuggestedReply]:
    """Guarantee 3 unique non-empty replies without robotic openers."""
    seen: set[str] = set()
    cleaned: list[SuggestedReply] = []
    fallbacks = [
        ("utama", "✦ Utama", "Halo Kak, boleh dibantu jelaskan sedikit detail kebutuhannya ya biar aku bantu arahkan yang paling pas."),
        ("singkat", "⚡ Singkat", "Siap Kak, sebentar aku bantu cek infonya dulu ya."),
        ("follow_up", "👉 Follow-up", "Kakak sedang cari informasi TOEFL ITP, TOEFL iBT, atau Kursus Persiapan ya?"),
    ]
    for item in items:
        txt = _strip_robotic_openers(item.text).strip()
        key = txt.lower()
        if txt and key not in seen:
            seen.add(key)
            cleaned.append(SuggestedReply(style=item.style, label=item.label, text=txt, faq_id=item.faq_id))
    idx = 0
    while len(cleaned) < 3 and idx < len(fallbacks):
        style, label, fb_txt = fallbacks[idx]
        idx += 1
        if fb_txt.lower() not in seen:
            seen.add(fb_txt.lower())
            cleaned.append(SuggestedReply(style=style, label=label, text=fb_txt, faq_id=None))
    return cleaned[:3]


def _build_deterministic_suggestions(
    latest_customer: str,
    combined_customer: str,
    cs_draft: Optional[str],
    matched_faqs: list[RecallCandidate],
    handover_reason: Optional[str],
    default_greeting: str = "Halo Kak",
) -> list[SuggestedReply]:
    top_faq = matched_faqs[0] if matched_faqs else None
    second_faq = matched_faqs[1] if len(matched_faqs) > 1 else None

    # 1) CS explicitly started typing a rough shorthand note -> expand into 3 natural options!
    if cs_draft and len(cs_draft.strip()) >= 2:
        draft = cs_draft.strip()
        utama = _deterministic_humanize(draft, "ramah_hangat", default_greeting=default_greeting)
        singkat = _deterministic_humanize(draft, "singkat", default_greeting=default_greeting)
        follow = _deterministic_humanize(draft, "santai_wa", default_greeting=default_greeting)
        if top_faq and top_faq.score >= 0.55 and follow == utama:
            follow = _category_follow_up(top_faq.category, top_faq, second_faq)
        return _ensure_distinct_3([
            SuggestedReply("utama", "✦ Utama", utama, top_faq.faq_id if top_faq else None),
            SuggestedReply("singkat", "⚡ Singkat", singkat, top_faq.faq_id if top_faq else None),
            SuggestedReply("follow_up", "👉 Follow-up", follow, top_faq.faq_id if top_faq else None),
        ])

    # 2) Complaint / refund / escalation -> safe empathetic de-escalation (no unauthorized promises)
    if handover_reason == "complaint_or_escalation":
        return _ensure_distinct_3([
            SuggestedReply(
                "utama",
                "✦ Empati",
                "Mohon maaf atas ketidaknyamanannya ya Kak 🙏 Boleh kirimkan nama lengkap, email pendaftaran, dan detail kendalanya supaya langsung kami bantu cek prioritas sekarang.",
                top_faq.faq_id if top_faq else None,
            ),
            SuggestedReply(
                "singkat",
                "⚡ Singkat",
                "Mohon maaf ya Kak atas kendalanya, boleh info nama & email pendaftarannya biar langsung aku eskalasi ke tim terkait sekarang?",
                top_faq.faq_id if top_faq else None,
            ),
            SuggestedReply(
                "follow_up",
                "👉 Follow-up",
                "Baik Kak, laporan Kakak langsung kami teruskan ke tim koordinator agar segera ditindaklanjuti ya. Boleh kirimkan bukti/screenshot kendalanya di sini?",
                top_faq.faq_id if top_faq else None,
            ),
        ])

    # 3) B2B / Negotiation -> route safely to PIC without making up custom discounts
    if handover_reason == "negotiation_or_b2b":
        return _ensure_distinct_3([
            SuggestedReply(
                "utama",
                "✦ Utama",
                "Terima kasih sudah menghubungi OSEE Kak 🙏 Untuk kerja sama institusi/grup, boleh infokan perkiraan jumlah peserta dan target jadwalnya agar kami siapkan penawaran resminya?",
                None,
            ),
            SuggestedReply(
                "singkat",
                "⚡ Singkat",
                "Siap Kak, untuk pendaftaran grup/institusi boleh info jumlah peserta & nama instansinya dulu ya biar kami teruskan ke tim kemitraan.",
                None,
            ),
            SuggestedReply(
                "follow_up",
                "👉 Follow-up",
                "Boleh sekalian info alamat email atau kontak PIC-nya ya Kak, supaya tim kami bisa kirimkan proposal & surat penawaran resminya hari ini.",
                None,
            ),
        ])

    # 4) Greeting-only customer message
    if _GREETING_RE.match(latest_customer) and (top_faq is None or top_faq.score < 0.50):
        return _ensure_distinct_3([
            SuggestedReply(
                "utama",
                "✦ Utama",
                f"{default_greeting}, selamat datang di OSEE 😊 Ada yang bisa aku bantu terkait tes TOEFL ITP, TOEFL iBT, atau kursus persiapan?",
                None,
            ),
            SuggestedReply(
                "singkat",
                "⚡ Singkat",
                f"{default_greeting}! Ada yang bisa aku bantu hari ini? 😊",
                None,
            ),
            SuggestedReply(
                "follow_up",
                "👉 Follow-up",
                f"{default_greeting}, lagi cari info jadwal tes terdekat, biaya, atau cara daftar ya? Infokan aja kebutuhannya biar langsung aku bantu 😊",
                None,
            ),
        ])

    # 5) Customer says they already paid / transferred
    if _PAYMENT_SENT_RE.search(latest_customer):
        return _ensure_distinct_3([
            SuggestedReply(
                "utama",
                "✦ Utama",
                "Terima kasih ya Kak sudah melakukan pembayaran 🙏 Boleh kirimkan screenshot bukti transfer serta nama lengkap & email pendaftarannya biar langsung aku bantu verifikasi sekarang?",
                top_faq.faq_id if top_faq else None,
            ),
            SuggestedReply(
                "singkat",
                "⚡ Singkat",
                "Siap Kak, boleh kirim bukti transfer + nama lengkap pendaftarannya ya biar langsung aku cek ✅",
                top_faq.faq_id if top_faq else None,
            ),
            SuggestedReply(
                "follow_up",
                "👉 Follow-up",
                "Baik Kak, sebentar aku cek dulu di sistem ya 🙏 Biasanya verifikasi VA/QRIS otomatis masuk dalam beberapa menit, nanti langsung aku kabari kalau sudah terkonfirmasi.",
                top_faq.faq_id if top_faq else None,
            ),
        ])

    # 6) Thanks / acknowledgement / closing
    if _THANKS_RE.match(latest_customer) and (top_faq is None or top_faq.score < 0.50):
        return _ensure_distinct_3([
            SuggestedReply(
                "utama",
                "✦ Utama",
                "Sama-sama Kak 😊 Jika nanti ada pertanyaan lain atau butuh bantuan pendaftaran, langsung chat lagi aja ya!",
                None,
            ),
            SuggestedReply(
                "singkat",
                "⚡ Singkat",
                "Sama-sama Kak, sukses selalu ya! 🙏",
                None,
            ),
            SuggestedReply(
                "follow_up",
                "👉 Follow-up",
                "Siap Kak, ditunggu kabar selanjutnya ya 😊 Kalau mau langsung booking slot tes terdekat, kabari aja kapan saja.",
                None,
            ),
        ])

    # 7) Strong grounded FAQ match (single or multi-intent!)
    if top_faq is not None and top_faq.score >= 0.35:
        primary_text = top_faq.answer_text.strip()
        # Multi-intent: if customer message is longer and 2nd FAQ from another category also scores high, blend succinctly
        if (
            second_faq is not None
            and second_faq.score >= 0.48
            and second_faq.category != top_faq.category
            and len(combined_customer.split()) >= 6
        ):
            extra = _shorten_answer(second_faq.answer_text)
            if extra and extra.lower() not in primary_text.lower():
                primary_text = f"{primary_text} {extra}"

        short_text = _shorten_answer(top_faq.answer_text)
        if short_text.lower() == primary_text.lower():
            short_text = f"Singkatnya Kak: {short_text}"
        follow_text = _category_follow_up(top_faq.category, top_faq, second_faq)
        return _ensure_distinct_3([
            SuggestedReply("utama", "✦ Utama", primary_text, top_faq.faq_id),
            SuggestedReply("singkat", "⚡ Singkat", short_text, top_faq.faq_id),
            SuggestedReply("follow_up", "👉 Follow-up", follow_text, top_faq.faq_id),
        ])

    # 8) General low-match fallback (safe clarifying questions, zero hallucination)
    return _ensure_distinct_3([
        SuggestedReply(
            "utama",
            "✦ Utama",
            f"{default_greeting}, boleh dibantu jelaskan sedikit detail kebutuhannya ya? Supaya aku bisa kirimkan info jadwal, biaya, atau panduan yang paling sesuai.",
            None,
        ),
        SuggestedReply(
            "singkat",
            "⚡ Singkat",
            "Boleh diperjelas sedikit maksud pertanyaannya ya Kak, biar langsung aku bantu cek infonya 🙏",
            None,
        ),
        SuggestedReply(
            "follow_up",
            "👉 Follow-up",
            "Kakak sedang butuh bantuan untuk TOEFL ITP Official, simulasi TOEFL iBT, TOEIC, atau kursus persiapan ya?",
            None,
        ),
    ])


def _parse_llm_suggestions(
    raw_output: str,
    allowed_numbers: set[str],
    top_faq_id: Optional[str],
) -> list[SuggestedReply] | None:
    match = _JSON_BLOCK_RE.search(raw_output or "")
    if not match:
        return None
    try:
        data = json.loads(match.group(0))
    except Exception:
        return None
    raw_items = data.get("suggestions") if isinstance(data, dict) else None
    if not isinstance(raw_items, list) or not raw_items:
        return None

    style_meta: list[tuple[SuggestStyle, str]] = [
        ("utama", "✦ Utama"),
        ("singkat", "⚡ Singkat"),
        ("follow_up", "👉 Follow-up"),
    ]
    parsed: list[SuggestedReply] = []
    for idx, (expected_style, default_label) in enumerate(style_meta):
        if idx >= len(raw_items) or not isinstance(raw_items[idx], dict):
            continue
        text = _strip_robotic_openers(str(raw_items[idx].get("text") or "").strip('"\' \n'))
        if len(text) < 10 or len(text) > 520:
            continue
        if _has_ungrounded_numbers(text, allowed_numbers):
            continue
        parsed.append(
            SuggestedReply(
                style=expected_style,
                label=default_label,
                text=text,
                faq_id=top_faq_id,
            )
        )
    return parsed if len(parsed) >= 2 else None


async def generate_chat_suggestions(
    session: AsyncSession,
    brand_id: str,
    messages: list[ChatTurn],
    cs_draft: Optional[str] = None,
    brand_rules: str = "",
    default_greeting: str = "Halo Kak",
    max_suggestions: int = 3,
    runtime_cfg: Optional[RuntimeLlmConfig] = None,
) -> SuggestResult:
    """Generate 1-3 grounded, ready-to-send Indonesian CS suggestions from live customer chat."""
    t0 = time.perf_counter()
    latest_customer, combined_customer = _extract_customer_focus(messages)
    recall_query = combined_customer or (cs_draft or "").strip()

    matched_faqs: list[RecallCandidate] = []
    if recall_query:
        matched_faqs, _ = await recall_faqs(
            session=session,
            brand_id=brand_id,
            raw_query=recall_query,
            top_k=3,
        )

    top_cat = matched_faqs[0].category if matched_faqs else None
    top_score = matched_faqs[0].score if matched_faqs else 0.0
    raw_handover = detect_handover_trigger(combined_customer, top_cat, top_score)
    # Only flag genuine escalation (complaint/refund or B2B negotiation), not casual low-score greetings
    handover_reason = raw_handover if raw_handover in ("complaint_or_escalation", "negotiation_or_b2b") else None
    handover_flag = handover_reason is not None

    deterministic_items = _build_deterministic_suggestions(
        latest_customer=latest_customer,
        combined_customer=combined_customer,
        cs_draft=cs_draft,
        matched_faqs=matched_faqs,
        handover_reason=handover_reason,
        default_greeting=default_greeting,
    )

    # Resolve UI-configured (DB) or env LLM config (OpenRouter / Gemini / Groq / OpenAI)
    cfg = runtime_cfg or await resolve_runtime_llm_config(session, brand_id)
    used_provider = "deterministic"
    used_model: Optional[str] = "local-deterministic"
    llm_error: Optional[str] = None
    final_items = deterministic_items

    if cfg.provider != "deterministic":
        if (cfg.provider == "openrouter" or cfg.from_db) and not cfg.model:
            llm_error = f"Model {cfg.provider} belum dipilih — pilih model sendiri di halaman AI Provider."
        else:
            allowed_num_source = "\n".join(
                [f.answer_text for f in matched_faqs]
                + [m.text for m in messages]
                + ([cs_draft] if cs_draft else [])
            )
            allowed_numbers = _extract_numeric_tokens(allowed_num_source)

            faq_context_lines = [
                f"- [{f.shortcut}] ({f.category}, skor={f.score:.2f}): {f.answer_text}"
                for f in matched_faqs
            ]
            chat_lines = [
                f"{'Customer' if m.role == 'customer' else 'CS'}: {m.text.strip()}"
                for m in messages[-6:]
                if m.text.strip()
            ]
            system_prompt = (
                f"{brand_rules}\n"
                "Kamu adalah asisten pengetikan cepat untuk CS WhatsApp Indonesia agar CS tidak perlu mengetik manual.\n"
                "TUGAS: Baca riwayat chat terakhir dan buat TEPAT 3 opsi balasan siap kirim dalam JSON murni:\n"
                '{"suggestions":[{"style":"utama","text":"..."},{"style":"singkat","text":"..."},{"style":"follow_up","text":"..."}]}\n'
                "ATURAN WAJIB:\n"
                "1. Gunakan bahasa WhatsApp Indonesia yang ramah, natural, sapaan 'Kak', 1-3 kalimat pendek.\n"
                "2. DILARANG memakai pembuka robotik ('Tentu saja!', 'Berikut adalah informasi...', 'Dengan senang hati').\n"
                "3. DILARANG KERAS mengarang harga, tanggal, jam, diskon, atau link yang tidak ada di FAKTA FAQ.\n"
                "4. 'utama' = jawaban lengkap ramah; 'singkat' = super ringkas 1 kalimat; 'follow_up' = mengarahkan langkah selanjutnya/tanya detail.\n"
                "5. Keluarkan HANYA objek JSON valid tanpa teks tambahan."
            )
            user_prompt = (
                "RIWAYAT CHAT TERAKHIR:\n"
                + "\n".join(chat_lines)
                + ("\n\nCATATAN SINGKAT CS (wajib dipakai): " + cs_draft.strip() if cs_draft and cs_draft.strip() else "")
                + "\n\nFAKTA FAQ RESMI (gunakan sebagai sumber kebenaran):\n"
                + ("\n".join(faq_context_lines) if faq_context_lines else "(Tidak ada FAQ spesifik cocok — jangan mengarang angka/harga)")
            )
            try:
                raw_llm = await _call_llm(system_prompt, user_prompt, max_tokens=512, runtime_cfg=cfg)
                if raw_llm:
                    top_id = matched_faqs[0].faq_id if matched_faqs else None
                    parsed = _parse_llm_suggestions(raw_llm, allowed_numbers, top_id)
                    if parsed:
                        by_style = {p.style: p for p in parsed}
                        merged = [by_style.get(det.style, det) for det in deterministic_items]
                        final_items = _ensure_distinct_3(merged)
                        used_provider = cfg.provider
                        used_model = cfg.model
                    else:
                        llm_error = "Respons LLM ditolak guard anti-halusinasi/JSON — fallback ke mode lokal."
                elif not cfg.api_key:
                    llm_error = f"API key {cfg.provider} belum diisi — fallback ke mode lokal."
            except Exception as exc:
                llm_error = f"{type(exc).__name__}: {str(exc)[:140]}"
                used_provider = "deterministic"
                used_model = "local-deterministic"
                final_items = deterministic_items

    latency_ms = max(1, int((time.perf_counter() - t0) * 1000))
    return SuggestResult(
        suggestions=final_items[:max_suggestions],
        matched_faqs=matched_faqs,
        handover_flag=handover_flag,
        handover_reason=handover_reason,
        provider=used_provider,
        latency_ms=latency_ms,
        model=used_model,
        llm_error=llm_error,
    )
