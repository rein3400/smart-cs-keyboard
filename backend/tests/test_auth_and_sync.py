import pytest
from httpx import AsyncClient


@pytest.mark.asyncio
async def test_health_and_seeded_admin_login(client: AsyncClient):
    r_health = await client.get("/healthz")
    assert r_health.status_code == 200
    assert r_health.json()["status"] == "ok"

    r_login = await client.post(
        "/api/v1/auth/login",
        json={"email": "admin@osee.co.id", "password": "AdminPass123!"},
    )
    assert r_login.status_code == 200, r_login.text
    body = r_login.json()
    assert body["access_token"]
    assert body["refresh_token"]
    assert body["user"]["role"] == "admin"
    assert body["user"]["brand_slug"] == "osee"


@pytest.mark.asyncio
async def test_remote_revoke_immediately_invalidates_cs_jwt_and_refresh(client: AsyncClient):
    # Admin logs in and creates a CS agent
    admin_tok = (
        await client.post(
            "/api/v1/auth/login",
            json={"email": "admin@osee.co.id", "password": "AdminPass123!"},
        )
    ).json()["access_token"]
    admin_headers = {"Authorization": f"Bearer {admin_tok}"}

    r_create = await client.post(
        "/api/v1/admin/users",
        headers=admin_headers,
        json={
            "email": "cs1@osee.co.id",
            "full_name": "Budi CS",
            "password": "CsPassword123!",
            "role": "cs",
        },
    )
    assert r_create.status_code == 201, r_create.text
    cs_user_id = r_create.json()["id"]

    # CS logs in
    cs_login = (
        await client.post(
            "/api/v1/auth/login",
            json={"email": "cs1@osee.co.id", "password": "CsPassword123!"},
        )
    ).json()
    cs_headers = {"Authorization": f"Bearer {cs_login['access_token']}"}

    # Before revoke: sync bootstrap succeeds
    r_ok = await client.get("/api/v1/sync/bootstrap?since_version=0", headers=cs_headers)
    assert r_ok.status_code == 200

    # Admin revokes CS user remotely
    r_rev = await client.post(f"/api/v1/admin/users/{cs_user_id}/revoke", headers=admin_headers)
    assert r_rev.status_code == 200

    # Immediately after revoke: existing access token AND refresh token MUST fail with 401
    r_denied = await client.get("/api/v1/sync/bootstrap?since_version=0", headers=cs_headers)
    assert r_denied.status_code == 401
    assert r_denied.json()["detail"] == "TOKEN_REVOKED"

    r_ref_denied = await client.post(
        "/api/v1/auth/refresh",
        json={"refresh_token": cs_login["refresh_token"]},
    )
    assert r_ref_denied.status_code == 401
    assert r_ref_denied.json()["detail"] == "TOKEN_REVOKED"


@pytest.mark.asyncio
async def test_faq_crud_and_delta_sync_versions(client: AsyncClient):
    tok = (
        await client.post(
            "/api/v1/auth/login",
            json={"email": "admin@osee.co.id", "password": "AdminPass123!"},
        )
    ).json()["access_token"]
    headers = {"Authorization": f"Bearer {tok}"}

    # Initial bootstrap should include seeded OSEE FAQs (>= 25) and default voice personas
    r0 = await client.get("/api/v1/sync/bootstrap?since_version=0", headers=headers)
    assert r0.status_code == 200
    d0 = r0.json()
    assert len(d0["faqs"]) >= 25
    assert len(d0["personas"]) >= 2
    assert d0["personas"][0]["code"] == "cs_wanita_ramah"
    assert "com.whatsapp" in d0["allowed_packages"]
    v0 = d0["server_version"]
    assert v0 > 0

    # Subsequent sync at current version returns 0 delta FAQs
    r_same = await client.get(f"/api/v1/sync/bootstrap?since_version={v0}", headers=headers)
    assert r_same.status_code == 200
    assert r_same.json()["faqs"] == []

    # Create a new FAQ -> version increments and delta sync returns only the new FAQ
    r_new = await client.post(
        "/api/v1/faqs",
        headers=headers,
        json={
            "shortcut": "/promo-desember",
            "category": "pembayaran",
            "title": "Promo Tes Desember",
            "answer_text": "Halo Kak, promo Desember diskon Rp 50.000 untuk pendaftaran sebelum tgl 20/12.",
            "utterances": ["ada promo bulan ini kak?", "diskon desember ada ga?"],
        },
    )
    assert r_new.status_code == 201, r_new.text
    faq_id = r_new.json()["id"]
    v1 = r_new.json()["version"]
    assert v1 > v0

    r_delta = await client.get(f"/api/v1/sync/bootstrap?since_version={v0}", headers=headers)
    delta_faqs = r_delta.json()["faqs"]
    assert len(delta_faqs) == 1
    assert delta_faqs[0]["shortcut"] == "/promo-desember"
    assert delta_faqs[0]["is_deleted"] is False

    # Soft delete FAQ -> delta sync from v1 returns tombstone is_deleted=True
    r_del = await client.delete(f"/api/v1/faqs/{faq_id}", headers=headers)
    assert r_del.status_code == 200
    r_delta2 = await client.get(f"/api/v1/sync/bootstrap?since_version={v1}", headers=headers)
    delta2 = r_delta2.json()["faqs"]
    assert len(delta2) == 1
    assert delta2[0]["id"] == faq_id
    assert delta2[0]["is_deleted"] is True
