import pytest
from httpx import AsyncClient


@pytest.mark.asyncio
async def test_production_rejects_default_insecure_secret_key(monkeypatch: pytest.MonkeyPatch):
    from app.config import get_settings, validate_runtime_security

    monkeypatch.setenv("APP_ENV", "production")
    monkeypatch.setenv("SECRET_KEY", "dev-insecure-secret-key-change-before-production-000000")
    get_settings.cache_clear()

    with pytest.raises(RuntimeError, match="INSECURE_SECRET_KEY"):
        validate_runtime_security()

    monkeypatch.setenv("SECRET_KEY", "a-strong-unique-64-char-production-secret-key-xyz9876543210abcdef")
    get_settings.cache_clear()
    validate_runtime_security()


@pytest.mark.asyncio
async def test_login_rate_limiter_blocks_brute_force_after_threshold(client: AsyncClient):
    # 10 consecutive wrong passwords -> 401; 11th attempt MUST be 429 RATE_LIMITED
    for i in range(10):
        r = await client.post(
            "/api/v1/auth/login",
            json={"email": "admin@osee.co.id", "password": f"WrongPass{i}!"},
        )
        assert r.status_code == 401

    r_blocked = await client.post(
        "/api/v1/auth/login",
        json={"email": "admin@osee.co.id", "password": "AdminPass123!"},
    )
    assert r_blocked.status_code == 429
    assert r_blocked.json()["detail"] == "RATE_LIMITED"


@pytest.mark.asyncio
async def test_admin_faq_edit_csv_template_and_mobile_download_page(client: AsyncClient):
    # Public /download page renders mobile APK install instructions without auth
    r_dl = await client.get("/download")
    assert r_dl.status_code == 200
    assert "OSEE Smart CS Keyboard" in r_dl.text
    assert "app-debug.apk" in r_dl.text or ".apk" in r_dl.text

    # Login as admin
    r_login = await client.post(
        "/admin/login",
        data={"email": "admin@osee.co.id", "password": "AdminPass123!"},
        follow_redirects=False,
    )
    assert r_login.status_code in (302, 303)
    client.cookies.set("admin_session", r_login.cookies["admin_session"])

    # Download CSV template
    r_tpl = await client.get("/admin/faqs/template.csv")
    assert r_tpl.status_code == 200
    assert "shortcut,category,title,answer_text,utterances" in r_tpl.text

    # Bulk CSV upload via Admin UI
    csv_body = (
        "shortcut,category,title,answer_text,utterances\n"
        "/csv-test-osee,pendaftaran,Tes Upload CSV,Halo Kak jawaban dari CSV.,tes csv osee|upload csv faq\n"
    )
    r_csv = await client.post(
        "/admin/faqs/import-csv",
        files={"file": ("faqs.csv", csv_body.encode("utf-8"), "text/csv")},
        follow_redirects=True,
    )
    assert r_csv.status_code == 200
    assert "/csv-test-osee" in r_csv.text

    # Fetch the created FAQ ID via API and edit it through /admin/faqs/{id}/edit
    tok = (
        await client.post(
            "/api/v1/auth/login",
            json={"email": "admin@osee.co.id", "password": "AdminPass123!"},
        )
    ).json()["access_token"]
    faqs = (await client.get("/api/v1/faqs", headers={"Authorization": f"Bearer {tok}"})).json()
    target = next(f for f in faqs if f["shortcut"] == "/csv-test-osee")

    r_edit_form = await client.get(f"/admin/faqs/{target['id']}/edit")
    assert r_edit_form.status_code == 200
    assert "Tes Upload CSV" in r_edit_form.text

    r_edit_save = await client.post(
        f"/admin/faqs/{target['id']}/edit",
        data={
            "shortcut": "/csv-test-osee",
            "category": "pembayaran",
            "title": "Tes Upload CSV Updated",
            "answer_text": "Jawaban sudah diperbarui via Admin Edit.",
            "tts_override": "Jawaban versi suara khusus.",
            "utterances": "pertanyaan baru edit\ntes edit faq",
        },
        follow_redirects=True,
    )
    assert r_edit_save.status_code == 200
    assert "Tes Upload CSV Updated" in r_edit_save.text
    assert "Jawaban sudah diperbarui via Admin Edit." in r_edit_save.text
