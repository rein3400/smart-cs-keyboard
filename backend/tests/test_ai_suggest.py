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


@pytest.mark.asyncio
async def test_ai_suggest_reads_customer_chat_returns_3_grounded_replies_and_zero_pii(
    client: AsyncClient,
):
    headers = await _login_headers(client)
    sentinel = "kode_rahasia_pelanggan_8839201"
    r = await client.post(
        "/api/v1/ai/suggest",
        headers=headers,
        json={
            "messages": [
                {"role": "customer", "text": f"Halo min, biaya TOEFL ITP brp ya? {sentinel}"},
            ],
            "source": "accessibility",
            "max_suggestions": 3,
        },
    )
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["latency_ms"] < 500
    assert body["provider"] == "deterministic"
    assert body["handover_flag"] is False
    assert len(body["suggestions"]) == 3

    styles = [s["style"] for s in body["suggestions"]]
    assert styles == ["utama", "singkat", "follow_up"]

    texts = [s["text"] for s in body["suggestions"]]
    assert len(set(texts)) == 3
    for t in texts:
        assert len(t) >= 15
        assert "tentu saja" not in t.lower()
        assert "berikut adalah informasi" not in t.lower()
        assert sentinel not in t

    # Top matched FAQ must be /biaya-itp and grounded price must appear in primary suggestion
    assert body["matched_faqs"][0]["shortcut"] == "/biaya-itp"
    assert "650.000" in body["suggestions"][0]["text"]

    # Zero-PII invariant: raw customer message MUST NOT exist in any DB table
    from app.db import get_session_factory

    async with get_session_factory()() as session:
        tables = (
            await session.execute(text("SELECT name FROM sqlite_master WHERE type='table'"))
        ).scalars().all()
        for tbl in tables:
            rows = (await session.execute(text(f"SELECT * FROM {tbl}"))).fetchall()
            for row in rows:
                assert sentinel not in str(row), f"Customer chat PII leaked into table {tbl}!"


@pytest.mark.asyncio
async def test_ai_suggest_handles_multiturn_split_customer_bubbles(client: AsyncClient):
    headers = await _login_headers(client)
    r = await client.post(
        "/api/v1/ai/suggest",
        headers=headers,
        json={
            "messages": [
                {"role": "cs", "text": "Halo Kak, ada yang bisa dibantu?"},
                {"role": "customer", "text": "min mau nanya"},
                {"role": "customer", "text": "jadwal toefl itp terdekat kapan ya?"},
            ],
            "source": "accessibility",
        },
    )
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["matched_faqs"][0]["shortcut"] == "/jadwal-itp"
    assert body["handover_flag"] is False
    assert "09.00" in body["suggestions"][0]["text"] or "rabu" in body["suggestions"][0]["text"].lower()


@pytest.mark.asyncio
async def test_ai_suggest_expands_cs_draft_preserving_numbers(client: AsyncClient):
    headers = await _login_headers(client)
    r = await client.post(
        "/api/v1/ai/suggest",
        headers=headers,
        json={
            "messages": [
                {"role": "customer", "text": "sabtu masih ada slot gak kak?"},
            ],
            "cs_draft": "slot sabtu penuh, arahkan ke minggu jam 13.00",
            "source": "draft",
        },
    )
    assert r.status_code == 200, r.text
    body = r.json()
    assert len(body["suggestions"]) == 3
    for s in body["suggestions"][:2]:
        assert "13.00" in s["text"]
        assert "tentu saja" not in s["text"].lower()


@pytest.mark.asyncio
async def test_ai_suggest_flags_complaint_handover_and_returns_empathetic_replies(client: AsyncClient):
    headers = await _login_headers(client)
    r = await client.post(
        "/api/v1/ai/suggest",
        headers=headers,
        json={
            "messages": [
                {"role": "customer", "text": "parah banget saya kecewa mau refund sekarang juga!"},
            ],
            "source": "notification",
        },
    )
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["handover_flag"] is True
    assert body["handover_reason"] == "complaint_or_escalation"
    assert "mohon maaf" in body["suggestions"][0]["text"].lower()


@pytest.mark.asyncio
async def test_ai_suggest_handles_greeting_and_payment_confirmation_naturally(client: AsyncClient):
    headers = await _login_headers(client)

    r_greet = await client.post(
        "/api/v1/ai/suggest",
        headers=headers,
        json={"messages": [{"role": "customer", "text": "Halo min"}]},
    )
    assert r_greet.status_code == 200
    b_greet = r_greet.json()
    assert b_greet["handover_flag"] is False
    assert "bantu" in b_greet["suggestions"][0]["text"].lower()

    r_paid = await client.post(
        "/api/v1/ai/suggest",
        headers=headers,
        json={"messages": [{"role": "customer", "text": "kak saya udah transfer ya barusan"}]},
    )
    assert r_paid.status_code == 200
    b_paid = r_paid.json()
    assert b_paid["handover_flag"] is False
    assert "bukti" in b_paid["suggestions"][0]["text"].lower() or "verifikasi" in b_paid["suggestions"][0]["text"].lower()


@pytest.mark.asyncio
async def test_ai_suggest_llm_accepts_grounded_json_and_rejects_hallucinated_price(
    client: AsyncClient,
    monkeypatch: pytest.MonkeyPatch,
):
    from app.config import get_settings
    from app.llm import suggest as suggest_mod

    headers = await _login_headers(client)
    monkeypatch.setenv("LLM_PROVIDER", "gemini")
    get_settings.cache_clear()

    # Case 1: LLM returns valid grounded JSON (with robotic opener that MUST be stripped)
    async def fake_llm_good(_sys: str, _usr: str, max_tokens: int = 512, runtime_cfg=None) -> str:
        return """```json
        {
          "suggestions": [
            {"style": "utama", "text": "Tentu saja! Biaya tes TOEFL ITP Online Official Rp 650.000 sudah termasuk e-certificate ETS ya Kak."},
            {"style": "singkat", "text": "Biaya TOEFL ITP Rp 650.000 ya Kak, skor langsung keluar setelah tes."},
            {"style": "follow_up", "text": "Kakak rencananya mau ikut jadwal tes di hari apa? Biar aku bantu daftarkan."}
          ]
        }
        ```"""

    monkeypatch.setattr(suggest_mod, "_call_llm", fake_llm_good)
    r_ok = await client.post(
        "/api/v1/ai/suggest",
        headers=headers,
        json={"messages": [{"role": "customer", "text": "biaya toefl itp berapa kak?"}]},
    )
    assert r_ok.status_code == 200, r_ok.text
    b_ok = r_ok.json()
    assert b_ok["provider"] == "gemini"
    assert "tentu saja" not in b_ok["suggestions"][0]["text"].lower()
    assert "650.000" in b_ok["suggestions"][0]["text"]

    # Case 2: LLM hallucinates fake price Rp 299.000 -> MUST reject and fall back to grounded FAQ!
    async def fake_llm_hallucinate(_sys: str, _usr: str, max_tokens: int = 512, runtime_cfg=None) -> str:
        return """{
          "suggestions": [
            {"style": "utama", "text": "Promo spesial Kak, biaya TOEFL ITP cuma Rp 299.000 hari ini!"},
            {"style": "singkat", "text": "Cuma Rp 299.000 aja Kak."},
            {"style": "follow_up", "text": "Diskon 75% berlaku sampai jam 23.00 ya Kak!"}
          ]
        }"""

    monkeypatch.setattr(suggest_mod, "_call_llm", fake_llm_hallucinate)
    r_hal = await client.post(
        "/api/v1/ai/suggest",
        headers=headers,
        json={"messages": [{"role": "customer", "text": "biaya toefl itp berapa kak?"}]},
    )
    assert r_hal.status_code == 200, r_hal.text
    b_hal = r_hal.json()
    assert b_hal["provider"] == "deterministic"
    for s in b_hal["suggestions"]:
        assert "299.000" not in s["text"]
        assert "75%" not in s["text"]
    assert "650.000" in b_hal["suggestions"][0]["text"]
    get_settings.cache_clear()


@pytest.mark.asyncio
async def test_ai_suggest_requires_auth(client: AsyncClient):
    r = await client.post(
        "/api/v1/ai/suggest",
        json={"messages": [{"role": "customer", "text": "biaya toefl itp?"}]},
    )
    assert r.status_code == 401


def test_ungrounded_number_guard_rejects_even_small_invented_promises():
    from app.llm.suggest import _has_ungrounded_numbers

    allowed = {"650.000"}
    assert _has_ungrounded_numbers("Biaya Rp 650.000 sudah resmi ETS ya Kak.", allowed) is False
    assert _has_ungrounded_numbers("Bisa dicicil 2 kali dalam 3 hari ya Kak.", allowed) is True
