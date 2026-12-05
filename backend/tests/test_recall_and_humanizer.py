import json
from pathlib import Path

import pytest
from httpx import AsyncClient
from sqlalchemy import text


async def _login_headers(client: AsyncClient) -> dict[str, str]:
    r = await client.post(
        "/api/v1/auth/login",
        json={"email": "admin@osee.co.id", "password": "AdminPass123!"},
    )
    assert r.status_code == 200
    return {"Authorization": f"Bearer {r.json()['access_token']}"}


def test_indonesian_wa_slang_normalizer():
    from app.faq.slang import normalize_wa_query

    assert normalize_wa_query("Kak biaya TOEFL ITP brp ya? bs buat CPNS gak?") == (
        "biaya toefl itp berapa bisa untuk cpns tidak"
    )
    assert normalize_wa_query("bsk ada jdwl tes ga min? kpn tgl terdekat?") == (
        "besok ada jadwal tes tidak kapan tanggal terdekat"
    )


@pytest.mark.asyncio
async def test_recall_endpoint_returns_top_candidates_and_stores_zero_pii(client: AsyncClient):
    headers = await _login_headers(client)
    sentinel_query = "kak biaya toefl itp brp ya kodeunik_pii_9918273645"

    r = await client.post(
        "/api/v1/recall",
        headers=headers,
        json={"query": sentinel_query, "top_k": 3},
    )
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["latency_ms"] < 500
    assert len(body["candidates"]) == 3
    assert body["candidates"][0]["shortcut"] == "/biaya-itp"
    assert body["candidates"][0]["score"] > 0.35

    # Zero-PII retention check: raw customer query MUST NOT be persisted in any DB table
    from app.db import get_session_factory

    async with get_session_factory()() as session:
        tables = (
            await session.execute(text("SELECT name FROM sqlite_master WHERE type='table'"))
        ).scalars().all()
        for tbl in tables:
            rows = (await session.execute(text(f"SELECT * FROM {tbl}"))).fetchall()
            for row in rows:
                assert "kodeunik_pii_9918273645" not in str(row), f"PII leaked in table {tbl}!"


@pytest.mark.asyncio
async def test_recall_100_query_indonesian_benchmark_meets_90pct_gate(client: AsyncClient):
    headers = await _login_headers(client)
    bench_path = Path(__file__).resolve().parents[1] / "evals" / "benchmark_queries_id.json"
    cases = json.loads(bench_path.read_text(encoding="utf-8"))
    assert len(cases) == 100

    hits_at_3 = 0
    hits_at_1 = 0
    latencies = []
    misses = []
    for c in cases:
        r = await client.post(
            "/api/v1/recall",
            headers=headers,
            json={"query": c["query"], "top_k": 3},
        )
        assert r.status_code == 200
        data = r.json()
        latencies.append(data["latency_ms"])
        shortcuts = [cand["shortcut"] for cand in data["candidates"]]
        if shortcuts and shortcuts[0] == c["expected_shortcut"]:
            hits_at_1 += 1
        if c["expected_shortcut"] in shortcuts:
            hits_at_3 += 1
        else:
            misses.append((c["query"], c["expected_shortcut"], shortcuts))

    recall_at_3 = hits_at_3 / len(cases)
    latencies.sort()
    p95 = latencies[int(0.95 * len(latencies))]
    assert recall_at_3 >= 0.90, f"Recall@3={recall_at_3:.2%}, misses={misses[:10]}"
    assert p95 < 250, f"p95 latency too high: {p95}ms"


@pytest.mark.asyncio
async def test_humanizer_all_tones_no_robotic_openers_and_preserves_numbers(client: AsyncClient):
    headers = await _login_headers(client)
    draft = "slot minggu depan penuh, arahkan ke tgl 20 jam 09.00 biaya 650.000"
    for tone in ("ramah_hangat", "santai_wa", "formal", "singkat"):
        r = await client.post(
            "/api/v1/draft/humanize",
            headers=headers,
            json={"draft_text": draft, "tone": tone, "context_question": "minggu depan ada slot?"},
        )
        assert r.status_code == 200, r.text
        out = r.json()["rewritten_text"]
        assert len(out) >= 15
        assert "tentu saja" not in out.lower()
        assert "berikut adalah informasi" not in out.lower()
        # Anti-hallucination: key numeric facts MUST survive intact
        assert "20" in out
        assert "09.00" in out
        assert "650.000" in out
