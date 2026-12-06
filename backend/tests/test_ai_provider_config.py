import pytest
from httpx import AsyncClient
from sqlalchemy import text


async def _login_token(client: AsyncClient, email: str = "admin@osee.co.id", password: str = "AdminPass123!") -> str:
    r = await client.post("/api/v1/auth/login", json={"email": email, "password": password})
    assert r.status_code == 200, r.text
    return r.json()["access_token"]


@pytest.mark.asyncio
async def test_openrouter_config_saved_via_api_encrypts_key_and_drives_ai_suggest(
    client: AsyncClient,
    monkeypatch: pytest.MonkeyPatch,
):
    tok = await _login_token(client)
    headers = {"Authorization": f"Bearer {tok}"}
    raw_key = "sk-or-v1-supersecretkey998877665544332211"

    # 1) Save OpenRouter provider + key + model via Admin API
    r_put = await client.put(
        "/api/v1/admin/ai-config",
        headers=headers,
        json={
            "provider": "openrouter",
            "model": "google/gemini-2.5-flash-lite",
            "api_key": raw_key,
        },
    )
    assert r_put.status_code == 200, r_put.text
    cfg = r_put.json()
    assert cfg["provider"] == "openrouter"
    assert cfg["model"] == "google/gemini-2.5-flash-lite"
    assert cfg["has_api_key"] is True
    assert raw_key not in str(cfg)
    assert cfg["api_key_masked"].startswith("sk-or-")
    assert cfg["api_key_masked"].endswith("2211")

    # 2) Verify raw API key is NEVER stored in plaintext in the DB
    from app.db import get_session_factory

    async with get_session_factory()() as session:
        rows = (await session.execute(text("SELECT api_key_encrypted FROM brand_ai_configs"))).fetchall()
        assert len(rows) == 1
        assert rows[0][0]
        assert raw_key not in rows[0][0]
        assert rows[0][0].startswith("enc1:")

    # 3) Updating only the model (blank api_key) preserves existing encrypted key
    r_put2 = await client.put(
        "/api/v1/admin/ai-config",
        headers=headers,
        json={
            "provider": "openrouter",
            "model": "openai/gpt-4o-mini",
        },
    )
    assert r_put2.status_code == 200, r_put2.text
    assert r_put2.json()["model"] == "openai/gpt-4o-mini"
    assert r_put2.json()["has_api_key"] is True

    # 4) Calling /api/v1/ai/suggest invokes OpenRouter endpoint with decrypted key & saved model
    captured = {}

    class FakeResp:
        def raise_for_status(self):
            return None

        def json(self):
            return {
                "choices": [
                    {
                        "message": {
                            "content": (
                                '{"suggestions":['
                                '{"style":"utama","text":"Halo Kak, biaya TOEFL ITP Online Official Rp 650.000 sudah termasuk e-certificate ETS ya."},'
                                '{"style":"singkat","text":"Biaya tes TOEFL ITP Rp 650.000 ya Kak, skor langsung keluar."},'
                                '{"style":"follow_up","text":"Mau sekalian aku bantu pilih jadwal tesnya Kak?"}'
                                "]}"
                            )
                        }
                    }
                ]
            }

    class FakeAsyncClient:
        def __init__(self, *args, **kwargs):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def post(self, url, headers=None, json=None):
            captured["url"] = url
            captured["headers"] = headers or {}
            captured["json"] = json or {}
            return FakeResp()

    from app.llm import humanizer as humanizer_mod

    monkeypatch.setattr(humanizer_mod.httpx, "AsyncClient", FakeAsyncClient)

    r_sug = await client.post(
        "/api/v1/ai/suggest",
        headers=headers,
        json={"messages": [{"role": "customer", "text": "min biaya toefl itp berapa ya?"}]},
    )
    assert r_sug.status_code == 200, r_sug.text
    body = r_sug.json()
    assert body["provider"] == "openrouter"
    assert captured["url"] == "https://openrouter.ai/api/v1/chat/completions"
    assert captured["headers"].get("Authorization") == f"Bearer {raw_key}"
    assert captured["json"].get("model") == "openai/gpt-4o-mini"
    assert "650.000" in body["suggestions"][0]["text"]


@pytest.mark.asyncio
async def test_web_admin_ai_provider_ui_saves_openrouter_masks_key_and_runs_live_tester(
    client: AsyncClient,
):
    # Login to Admin Web UI
    r_login = await client.post(
        "/admin/login",
        data={"email": "admin@osee.co.id", "password": "AdminPass123!"},
        follow_redirects=False,
    )
    assert r_login.status_code in (302, 303)
    client.cookies.set("admin_session", r_login.cookies["admin_session"])

    # Visit /admin/ai — before selecting a model, model MUST NOT be forced to a hardcoded default
    r_page = await client.get("/admin/ai")
    assert r_page.status_code == 200
    assert "OpenRouter" in r_page.text
    assert "openrouter-models" in r_page.text

    # Submitting OpenRouter from Web UI with empty model MUST NOT silently auto-pick a default
    r_empty = await client.post(
        "/admin/ai",
        data={
            "provider": "openrouter",
            "model": "",
            "api_key": "",
        },
        follow_redirects=True,
    )
    assert r_empty.status_code == 200
    assert "Model wajib dipilih" in r_empty.text

    # Submit OpenRouter config from Web UI
    secret_key = "sk-or-v1-webui-secret-key-abc123456789"
    r_save = await client.post(
        "/admin/ai",
        data={
            "provider": "openrouter",
            "model": "anthropic/claude-3.5-haiku",
            "api_key": secret_key,
            "default_greeting": "Halo Kak",
            "system_prompt_rules": "Jawab ramah ala CS OSEE.",
            "temperature": "0.30",
        },
        follow_redirects=True,
    )
    assert r_save.status_code == 200
    assert "anthropic/claude-3.5-haiku" in r_save.text
    # Plaintext key MUST NEVER appear in HTML output
    assert secret_key not in r_save.text
    assert "6789" in r_save.text

    # Run HTMX live AI Suggest tester partial
    r_sim = await client.post(
        "/admin/partials/ai-suggest-test",
        data={"customer_message": "min biaya toefl itp brp ya?", "cs_draft": ""},
    )
    assert r_sim.status_code == 200
    assert "Utama" in r_sim.text
    assert "650.000" in r_sim.text


@pytest.mark.asyncio
async def test_non_admin_cs_user_cannot_access_or_modify_ai_config(client: AsyncClient):
    admin_tok = await _login_token(client)
    admin_h = {"Authorization": f"Bearer {admin_tok}"}
    r_create = await client.post(
        "/api/v1/admin/users",
        headers=admin_h,
        json={
            "email": "cs_ai_test@osee.co.id",
            "full_name": "CS Agen",
            "password": "CsPassword123!",
            "role": "cs",
        },
    )
    assert r_create.status_code == 201
    cs_tok = await _login_token(client, "cs_ai_test@osee.co.id", "CsPassword123!")
    cs_h = {"Authorization": f"Bearer {cs_tok}"}

    assert (await client.get("/api/v1/admin/ai-config", headers=cs_h)).status_code == 403
    assert (
        await client.put(
            "/api/v1/admin/ai-config",
            headers=cs_h,
            json={"provider": "openrouter", "model": "openai/gpt-4o-mini"},
        )
    ).status_code == 403


def test_secret_encryption_roundtrip_and_tamper_rejection():
    from app.llm.provider_config import decrypt_secret, encrypt_secret, mask_api_key

    raw = "sk-or-v1-abcdef0123456789"
    enc = encrypt_secret(raw)
    assert enc.startswith("enc1:")
    assert raw not in enc
    assert decrypt_secret(enc) == raw
    # Tampering with ciphertext MUST fail MAC verification safely
    tampered = enc[:-2] + ("AA" if not enc.endswith("AA") else "BB")
    assert decrypt_secret(tampered) == ""
    assert mask_api_key(raw) == "sk-or-••••••••6789"


@pytest.mark.asyncio
async def test_ai_config_requires_explicit_model_selection_for_openrouter(client: AsyncClient):
    tok = await _login_token(client)
    headers = {"Authorization": f"Bearer {tok}"}

    r_missing = await client.put(
        "/api/v1/admin/ai-config",
        headers=headers,
        json={"provider": "openrouter", "model": "   "},
    )
    assert r_missing.status_code == 400
    assert r_missing.json()["detail"] == "MODEL_REQUIRED"

    # Deterministic mode does not require a remote model
    r_det = await client.put(
        "/api/v1/admin/ai-config",
        headers=headers,
        json={"provider": "deterministic", "model": ""},
    )
    assert r_det.status_code == 200
    assert r_det.json()["provider"] == "deterministic"


@pytest.mark.asyncio
async def test_openrouter_models_catalog_endpoint_and_ui_partial_search_and_free_filter(
    client: AsyncClient,
    monkeypatch: pytest.MonkeyPatch,
):
    from app.llm import provider_config as cfg_mod

    sample_models = [
        {
            "id": "anthropic/claude-3.5-haiku",
            "name": "Anthropic: Claude 3.5 Haiku",
            "context_length": 200000,
            "pricing": {"prompt": "0.0000008", "completion": "0.000004"},
        },
        {
            "id": "meta-llama/llama-3.3-70b-instruct:free",
            "name": "Meta: Llama 3.3 70B Instruct (free)",
            "context_length": 131072,
            "pricing": {"prompt": "0", "completion": "0"},
        },
        {
            "id": "openai/gpt-4o-mini",
            "name": "OpenAI: GPT-4o Mini",
            "context_length": 128000,
            "pricing": {"prompt": "0.00000015", "completion": "0.0000006"},
        },
    ]

    class FakeResp:
        def raise_for_status(self):
            return None

        def json(self):
            return {"data": sample_models}

    class FakeAsyncClient:
        def __init__(self, *args, **kwargs):
            pass

        async def __aenter__(self):
            return self

        async def __aexit__(self, *args):
            return False

        async def get(self, url, headers=None):
            assert url == "https://openrouter.ai/api/v1/models"
            return FakeResp()

    cfg_mod.clear_openrouter_models_cache()
    monkeypatch.setattr(cfg_mod.httpx, "AsyncClient", FakeAsyncClient)

    tok = await _login_token(client)
    headers = {"Authorization": f"Bearer {tok}"}

    # Search by keyword
    r_all = await client.get("/api/v1/admin/openrouter/models?q=claude", headers=headers)
    assert r_all.status_code == 200, r_all.text
    items = r_all.json()["models"]
    assert len(items) == 1
    assert items[0]["id"] == "anthropic/claude-3.5-haiku"
    assert items[0]["is_free"] is False

    # Filter free only
    r_free = await client.get("/api/v1/admin/openrouter/models?free_only=true", headers=headers)
    assert r_free.status_code == 200
    free_items = r_free.json()["models"]
    assert len(free_items) == 1
    assert free_items[0]["id"] == "meta-llama/llama-3.3-70b-instruct:free"
    assert free_items[0]["is_free"] is True

    # Web Admin HTMX partial renders selectable model buttons
    r_login = await client.post(
        "/admin/login",
        data={"email": "admin@osee.co.id", "password": "AdminPass123!"},
        follow_redirects=False,
    )
    client.cookies.set("admin_session", r_login.cookies["admin_session"])
    r_part = await client.get("/admin/partials/openrouter-models?q=gpt-4o")
    assert r_part.status_code == 200
    assert "openai/gpt-4o-mini" in r_part.text
    assert "OpenAI: GPT-4o Mini" in r_part.text
