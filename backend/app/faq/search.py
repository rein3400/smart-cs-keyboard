"""Hybrid semantic + trigram + lexical FAQ recall engine (zero-PII logging)."""
from __future__ import annotations

import time
from dataclasses import dataclass

import numpy as np
from sqlalchemy import select
from sqlalchemy.ext.asyncio import AsyncSession

from app.faq.embeddings import char_trigram_jaccard, cosine_similarity, decode_embedding, embed_text
from app.faq.slang import normalize_wa_query
from app.models import Faq, FaqUtterance


@dataclass(slots=True)
class RecallCandidate:
    faq_id: str
    shortcut: str
    category: str
    title: str
    answer_text: str
    score: float
    match_reason: str


def _token_overlap(q_tokens: set[str], doc_tokens: set[str]) -> float:
    if not q_tokens or not doc_tokens:
        return 0.0
    inter = len(q_tokens & doc_tokens)
    if inter == 0:
        return 0.0
    # Dice-like overlap biased slightly toward covering document intent tokens
    return (2.0 * inter) / (len(q_tokens) + len(doc_tokens))


async def recall_faqs(
    session: AsyncSession,
    brand_id: str,
    raw_query: str,
    top_k: int = 3,
) -> tuple[list[RecallCandidate], int]:
    """Return top_k ranked FAQ candidates and measured latency_ms. Never persists raw_query."""
    t0 = time.perf_counter()
    q_clean = raw_query.strip()
    if not q_clean:
        return [], 0

    # Fetch active FAQs and their indexed utterances for this brand (hundreds of rows -> <5ms)
    faqs = (
        await session.execute(
            select(Faq).where(Faq.brand_id == brand_id, Faq.is_deleted.is_(False))
        )
    ).scalars().all()
    if not faqs:
        return [], int((time.perf_counter() - t0) * 1000)

    faq_by_id = {f.id: f for f in faqs}

    # Exact shortcut match short-circuit
    if q_clean.startswith("/"):
        q_low = q_clean.lower()
        exact = [f for f in faqs if f.shortcut.lower().startswith(q_low)]
        if exact:
            exact.sort(key=lambda f: (0 if f.shortcut.lower() == q_low else 1, len(f.shortcut)))
            ms = max(1, int((time.perf_counter() - t0) * 1000))
            return (
                [
                    RecallCandidate(
                        faq_id=f.id,
                        shortcut=f.shortcut,
                        category=f.category,
                        title=f.title,
                        answer_text=f.answer_text,
                        score=1.0 if f.shortcut.lower() == q_low else 0.92,
                        match_reason="shortcut_match",
                    )
                    for f in exact[:top_k]
                ],
                ms,
            )

    q_norm = normalize_wa_query(q_clean) or q_clean.lower()
    q_vec = np.asarray(await embed_text(q_norm), dtype=np.float32)
    q_tokens = set(q_norm.split())

    utterances = (
        await session.execute(
            select(FaqUtterance).where(FaqUtterance.brand_id == brand_id)
        )
    ).scalars().all()

    # Track best utterance score per FAQ across three complementary signals
    best_vec: dict[str, float] = {}
    best_trgm: dict[str, float] = {}
    best_lex: dict[str, float] = {}

    for u in utterances:
        if u.faq_id not in faq_by_id:
            continue
        u_vec = decode_embedding(u.embedding_json)
        v_score = max(0.0, cosine_similarity(q_vec, u_vec))
        t_score = char_trigram_jaccard(q_norm, u.normalized_text)
        l_score = _token_overlap(q_tokens, set(u.normalized_text.split()))

        if v_score > best_vec.get(u.faq_id, -1.0):
            best_vec[u.faq_id] = v_score
        if t_score > best_trgm.get(u.faq_id, -1.0):
            best_trgm[u.faq_id] = t_score
        if l_score > best_lex.get(u.faq_id, -1.0):
            best_lex[u.faq_id] = l_score

    # Also score directly against normalized FAQ title + answer snippet as safety net
    for fid, faq in faq_by_id.items():
        title_norm = normalize_wa_query(f"{faq.title} {faq.shortcut.replace('/', ' ').replace('-', ' ')}")
        ans_norm = normalize_wa_query(faq.answer_text[:240])
        title_lex = _token_overlap(q_tokens, set(title_norm.split()))
        ans_lex = _token_overlap(q_tokens, set(ans_norm.split())) * 0.7
        t_title = char_trigram_jaccard(q_norm, title_norm)
        best_lex[fid] = max(best_lex.get(fid, 0.0), title_lex, ans_lex)
        best_trgm[fid] = max(best_trgm.get(fid, 0.0), t_title)

    # Reciprocal Rank Fusion + calibrated weighted score (0..1)
    fids = list(faq_by_id.keys())
    vec_rank = {fid: rank for rank, fid in enumerate(sorted(fids, key=lambda x: best_vec.get(x, 0.0), reverse=True), 1)}
    trgm_rank = {fid: rank for rank, fid in enumerate(sorted(fids, key=lambda x: best_trgm.get(x, 0.0), reverse=True), 1)}
    lex_rank = {fid: rank for rank, fid in enumerate(sorted(fids, key=lambda x: best_lex.get(x, 0.0), reverse=True), 1)}

    scored: list[tuple[float, float, str]] = []
    for fid in fids:
        v = best_vec.get(fid, 0.0)
        t = best_trgm.get(fid, 0.0)
        l = best_lex.get(fid, 0.0)
        rrf = (1.5 / (12 + vec_rank[fid])) + (1.0 / (12 + trgm_rank[fid])) + (1.2 / (12 + lex_rank[fid]))
        raw_blend = 0.50 * v + 0.25 * t + 0.25 * l
        # Combine calibrated raw similarity with RRF consensus for stable confidence & ranking
        final_rank_score = 0.65 * raw_blend + 0.35 * (rrf * 3.5)
        confidence = min(0.99, round(max(raw_blend, 0.5 * v + 0.5 * l) * 1.18, 4))
        scored.append((final_rank_score, confidence, fid))

    scored.sort(key=lambda x: x[0], reverse=True)
    ms = max(1, int((time.perf_counter() - t0) * 1000))

    results: list[RecallCandidate] = []
    for _, conf, fid in scored[:top_k]:
        f = faq_by_id[fid]
        reason = "hybrid_semantic"
        if best_lex.get(fid, 0.0) >= 0.65:
            reason = "hybrid_exact_intent"
        results.append(
            RecallCandidate(
                faq_id=f.id,
                shortcut=f.shortcut,
                category=f.category,
                title=f.title,
                answer_text=f.answer_text,
                score=conf,
                match_reason=reason,
            )
        )
    return results, ms
