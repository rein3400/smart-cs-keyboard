import pytest
from httpx import AsyncClient


@pytest.mark.asyncio
async def test_admin_ui_auth_guard_login_crud_and_live_recall_sim(client: AsyncClient):
    # Unauthenticated visit redirects to /admin/login
    r_unauth = await client.get("/admin", follow_redirects=False)
    assert r_unauth.status_code in (302, 303, 307)
    assert "/admin/login" in r_unauth.headers["location"]

    # Login page renders cleanly
    r_login_page = await client.get("/admin/login")
    assert r_login_page.status_code == 200
    assert "Smart CS AI Keyboard" in r_login_page.text

    # POST login sets HttpOnly cookie and redirects to /admin
    r_post = await client.post(
        "/admin/login",
        data={"email": "admin@osee.co.id", "password": "AdminPass123!"},
        follow_redirects=False,
    )
    assert r_post.status_code in (302, 303)
    assert "admin_session" in r_post.cookies
    client.cookies.set("admin_session", r_post.cookies["admin_session"])

    # Dashboard renders OSEE brand, seeded FAQs, and navigation tabs
    r_dash = await client.get("/admin")
    assert r_dash.status_code == 200
    assert "OSEE" in r_dash.text
    assert "/biaya-itp" in r_dash.text

    # Create FAQ via Admin HTMX form and verify readback persistence
    r_add = await client.post(
        "/admin/faqs/create",
        data={
            "shortcut": "/test-admin-faq",
            "category": "pendaftaran",
            "title": "FAQ Uji Admin",
            "answer_text": "Halo Kak, ini jawaban uji dari Admin UI.",
            "utterances": "tes uji admin\ncoba faq admin",
        },
        follow_redirects=True,
    )
    assert r_add.status_code == 200
    assert "/test-admin-faq" in r_add.text

    # Live Recall Simulator HTMX partial
    r_sim = await client.post(
        "/admin/partials/recall-test",
        data={"query": "kak biaya tes itp brp?"},
    )
    assert r_sim.status_code == 200
    assert "/biaya-itp" in r_sim.text

    # Voice Studio & Live TTS preview partial
    r_voice = await client.get("/admin/voice")
    assert r_voice.status_code == 200
    assert "id-ID-GadisNeural" in r_voice.text

    r_tts = await client.post(
        "/admin/partials/tts-test",
        data={"text": "Biaya tes OSEE Rp 650rb tgl 12/12."},
    )
    assert r_tts.status_code == 200
    assert "<audio" in r_tts.text
    assert "enam ratus lima puluh ribu rupiah" in r_tts.text.lower()

    # Team Users page & AnyChat Monitor page render cleanly
    r_users = await client.get("/admin/users")
    assert r_users.status_code == 200
    assert "admin@osee.co.id" in r_users.text

    r_ac = await client.get("/admin/anychat")
    assert r_ac.status_code == 200
    assert "/api/v1/webhooks/anychat" in r_ac.text
