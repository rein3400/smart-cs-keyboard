"""Embedding provider abstraction: deterministic local char/word n-gram projection, Gemini, or OpenAI."""
from __future__ import annotations

import hashlib
import json
import math
from typing import Sequence

import httpx
import numpy as np

from app.config import get_settings

EMBED_DIM = 768


def _local_hash_embed(text: str, dim: int = EMBED_DIM) -> list[float]:
    """Deterministic multilingual character 3/4-gram + word 1/2-gram hashed embedding.

    Runs in <0.5ms with zero API cost, handles Indonesian morphology/typos cleanly,
    and matches the 768-dim pgvector column contract used by Gemini text-embedding-004.
    """
    vec = np.zeros(dim, dtype=np.float32)
    s = text.lower().strip()
    if not s:
        return vec.tolist()

    words = s.split()
    features: list[tuple[str, float]] = []
    for w in words:
        features.append((f"w:{w}", 2.2))
        padded = f"<{w}>"
        for n in (3, 4):
            if len(padded) >= n:
                for i in range(len(padded) - n + 1):
                    features.append((f"c{n}:{padded[i:i+n]}", 0.65))
    for i in range(len(words) - 1):
        features.append((f"b:{words[i]}_{words[i+1]}", 1.8))

    for feat, weight in features:
        h = hashlib.blake2b(feat.encode("utf-8"), digest_size=8).digest()
        idx = int.from_bytes(h[:4], "little") % dim
        sign = 1.0 if (h[4] & 1) == 0 else -1.0
        vec[idx] += sign * weight

    norm = float(np.linalg.norm(vec))
    if norm > 0.0:
        vec /= norm
    return vec.tolist()


async def embed_text(text: str) -> list[float]:
    settings = get_settings()
    provider = settings.embedding_provider.lower()

    if provider == "gemini" and settings.gemini_api_key:
        url = (
            "https://generativelanguage.googleapis.com/v1beta/models/"
            f"text-embedding-004:embedContent?key={settings.gemini_api_key}"
        )
        async with httpx.AsyncClient(timeout=8.0) as client:
            resp = await client.post(
                url,
                json={"model": "models/text-embedding-004", "content": {"parts": [{"text": text}]}},
            )
            resp.raise_for_status()
            vals = resp.json()["embedding"]["values"]
            return [float(x) for x in vals[:EMBED_DIM]]

    if provider == "openai" and settings.openai_api_key:
        async with httpx.AsyncClient(timeout=8.0) as client:
            resp = await client.post(
                "https://api.openai.com/v1/embeddings",
                headers={"Authorization": f"Bearer {settings.openai_api_key}"},
                json={"model": "text-embedding-3-small", "input": text, "dimensions": EMBED_DIM},
            )
            resp.raise_for_status()
            return [float(x) for x in resp.json()["data"][0]["embedding"]]

    return _local_hash_embed(text)


def encode_embedding(vec: Sequence[float]) -> str:
    return json.dumps([round(float(x), 5) for x in vec], separators=(",", ":"))


def decode_embedding(raw: str) -> np.ndarray:
    return np.asarray(json.loads(raw), dtype=np.float32)


def cosine_similarity(a: np.ndarray, b: np.ndarray) -> float:
    denom = float(np.linalg.norm(a) * np.linalg.norm(b))
    if denom <= 1e-12:
        return 0.0
    return float(np.dot(a, b) / denom)


def char_trigram_jaccard(a: str, b: str) -> float:
    """Fast pg_trgm-equivalent trigram similarity for local SQLite parity."""
    def trigrams(s: str) -> set[str]:
        s = f"  {s.lower().strip()} "
        if len(s) < 3:
            return {s}
        return {s[i : i + 3] for i in range(len(s) - 2)}

    ta, tb = trigrams(a), trigrams(b)
    if not ta or not tb:
        return 0.0
    inter = len(ta & tb)
    union = len(ta | tb)
    return inter / union if union else 0.0
