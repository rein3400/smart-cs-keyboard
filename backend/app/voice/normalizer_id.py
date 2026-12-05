"""Deterministic Indonesian TTS text normalizer + brand pronunciation dictionary."""
from __future__ import annotations

import re
from typing import Iterable, Tuple

_ONES = ["nol", "satu", "dua", "tiga", "empat", "lima", "enam", "tujuh", "delapan", "sembilan"]

_MONTHS_ID = {
    1: "Januari",
    2: "Februari",
    3: "Maret",
    4: "April",
    5: "Mei",
    6: "Juni",
    7: "Juli",
    8: "Agustus",
    9: "September",
    10: "Oktober",
    11: "November",
    12: "Desember",
}

_TZ_MAP = {
    "WIB": "waktu Indonesia barat",
    "WITA": "waktu Indonesia tengah",
    "WIT": "waktu Indonesia timur",
}


def int_to_indonesian(n: int) -> str:
    """Convert non-negative integer into natural Indonesian spoken words."""
    if n < 0:
        return "minus " + int_to_indonesian(-n)
    if n < 10:
        return _ONES[n]
    if n == 10:
        return "sepuluh"
    if n == 11:
        return "sebelas"
    if n < 20:
        return f"{_ONES[n - 10]} belas"
    if n < 100:
        tens, rem = divmod(n, 10)
        return f"{_ONES[tens]} puluh" + (f" {int_to_indonesian(rem)}" if rem else "")
    if n < 200:
        rem = n - 100
        return "seratus" + (f" {int_to_indonesian(rem)}" if rem else "")
    if n < 1000:
        hundreds, rem = divmod(n, 100)
        return f"{_ONES[hundreds]} ratus" + (f" {int_to_indonesian(rem)}" if rem else "")
    if n < 2000:
        rem = n - 1000
        return "seribu" + (f" {int_to_indonesian(rem)}" if rem else "")
    if n < 1_000_000:
        thousands, rem = divmod(n, 1000)
        return f"{int_to_indonesian(thousands)} ribu" + (f" {int_to_indonesian(rem)}" if rem else "")
    if n < 1_000_000_000:
        millions, rem = divmod(n, 1_000_000)
        return f"{int_to_indonesian(millions)} juta" + (f" {int_to_indonesian(rem)}" if rem else "")
    billions, rem = divmod(n, 1_000_000_000)
    return f"{int_to_indonesian(billions)} miliar" + (f" {int_to_indonesian(rem)}" if rem else "")


def _digits_to_words(digits: str) -> str:
    return " ".join(_ONES[int(ch)] for ch in digits if ch.isdigit())


def normalize_text_for_tts(
    text: str,
    pronunciation_rules: Iterable[Tuple[str, str, bool]] = (),
) -> str:
    """Normalize Indonesian currency, dates, times, phones, abbreviations, and brand terms for natural TTS."""
    s = text.strip()
    if not s:
        return ""

    # 1. Apply custom brand pronunciation dictionary first (sorted by caller priority)
    for source_term, spoken_form, is_regex in pronunciation_rules:
        if not source_term:
            continue
        if is_regex:
            s = re.sub(source_term, spoken_form, s, flags=re.IGNORECASE)
        else:
            s = re.sub(rf"(?<!\w){re.escape(source_term)}(?!\w)", spoken_form, s, flags=re.IGNORECASE)

    # 2. Phone numbers (Indonesian 08xx / +628xx) -> read digit by digit
    def _rep_phone(m: re.Match[str]) -> str:
        raw = m.group(0)
        prefix = "plus " if raw.startswith("+") else ""
        digits = re.sub(r"\D", "", raw)
        return prefix + _digits_to_words(digits)

    s = re.sub(r"(?:\+62|0)8[\d\-\s]{7,14}\d", _rep_phone, s)

    # 3. Currency shorthand: Rp 350rb / Rp 1,5jt / Rp 1.250.000
    def _rep_rp_unit(m: re.Match[str]) -> str:
        num_str = m.group(1).replace(",", ".")
        unit = m.group(2).lower()
        val = float(num_str)
        mult = 1_000 if unit in ("rb", "ribu", "k") else 1_000_000
        return f"{int_to_indonesian(int(round(val * mult)))} rupiah"

    s = re.sub(r"\bRp\.?\s*(\d+(?:[.,]\d+)?)\s*(rb|ribu|jt|juta|k)\b", _rep_rp_unit, s, flags=re.IGNORECASE)

    def _rep_rp_full(m: re.Match[str]) -> str:
        digits = m.group(1).replace(".", "")
        if not digits.isdigit():
            return m.group(0)
        return f"{int_to_indonesian(int(digits))} rupiah"

    s = re.sub(r"\bRp\.?\s*(\d{1,3}(?:\.\d{3})+|\d+)(?:,-|,\d{2})?\b", _rep_rp_full, s, flags=re.IGNORECASE)

    # 4. Dates: tgl 12/12 or tanggal 5/11/2026
    def _rep_date(m: re.Match[str]) -> str:
        day = int(m.group(1))
        month = int(m.group(2))
        year = m.group(3)
        month_name = _MONTHS_ID.get(month)
        if not (1 <= day <= 31 and month_name):
            return m.group(0)
        base = f"tanggal {int_to_indonesian(day)} {month_name}"
        if year and year.isdigit():
            base += f" {int_to_indonesian(int(year))}"
        return base

    s = re.sub(
        r"\b(?:tgl\.?|tanggal)\s*(\d{1,2})[/-](\d{1,2})(?:[/-](\d{4}))?\b",
        _rep_date,
        s,
        flags=re.IGNORECASE,
    )

    # 5. Times: 10.00 WIB / jam 09:30 WIB / 08.00-21.00 WIB
    def _rep_time(m: re.Match[str]) -> str:
        hour = int(m.group(1))
        minute = int(m.group(2))
        tz = m.group(3).upper()
        if not (0 <= hour <= 23 and 0 <= minute <= 59):
            return m.group(0)
        tz_spoken = _TZ_MAP.get(tz, tz)
        if minute == 0:
            return f"pukul {int_to_indonesian(hour)} {tz_spoken}"
        return f"pukul {int_to_indonesian(hour)} lewat {int_to_indonesian(minute)} {tz_spoken}"

    s = re.sub(
        r"\b(?:jam\s+|pukul\s+)?(\d{1,2})[.:](\d{2})\s*(WIB|WITA|WIT)\b",
        _rep_time,
        s,
        flags=re.IGNORECASE,
    )

    # 6. Percentages: 50% -> lima puluh persen
    s = re.sub(
        r"\b(\d+)\s*%",
        lambda m: f"{int_to_indonesian(int(m.group(1)))} persen",
        s,
    )

    # 7. Common Indonesian chat abbreviations
    abbr_replacements = [
        (r"\bs/d\b", "sampai dengan"),
        (r"\bs\.d\.?\b", "sampai dengan"),
        (r"\btgl\.?\b", "tanggal"),
        (r"\bWA\b", "WhatsApp"),
        (r"\bH-(\d+)\b", lambda m: f"ha min {int_to_indonesian(int(m.group(1)))}"),
        (r"\b(\d+)x\b", lambda m: f"{int_to_indonesian(int(m.group(1)))} kali"),
        (r"\bmin\.\s*", "minimal "),
        (r"\bmaks\.\s*", "maksimal "),
    ]
    for pat, rep in abbr_replacements:
        s = re.sub(pat, rep, s, flags=re.IGNORECASE if pat != r"\bWA\b" else 0)

    # 8. Strip markdown symbols that sound weird in TTS
    s = re.sub(r"[*_`~#]+", "", s)
    s = re.sub(r"\s+", " ", s).strip()
    return s
