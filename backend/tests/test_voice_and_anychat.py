from datetime import timedelta

import pytest
from httpx import AsyncClient
from sqlalchemy import select


async def _login_headers(client: AsyncClient) -> dict[str, str]:
    r = await client.post(
        "/api/v1/auth/login",
        json={"email": "admin@osee.co.id", "password": "AdminPass123!"},
    )
    assert r.status_code == 200
    return {"Authorization": f"Bearer {r.json()['access_token']}"}


def test_indonesian_tts_text_normalizer_comprehensive():
    from app.voice.normalizer_id import normalize_text_for_tts

    rules = [
        ("OSEE", "Osi", False),
        ("TOEFL iBT", "Tufel ai bi ti", False),
        ("QRIS", "Kyu Ris", False),
    ]

    assert "tiga ratus lima puluh ribu rupiah" in normalize_text_for_tts("Biaya Rp 350rb", rules).lower()
    assert "satu juta dua ratus lima puluh ribu rupiah" in normalize_text_for_tts("Harga Rp 1.250.000", rules).lower()
    assert "enam ratus lima puluh ribu rupiah" in normalize_text_for_tts("Rp 650.000", rules).lower()
    assert "tanggal dua belas desember" in normalize_text_for_tts("Jadwal tgl 12/12", rules).lower()
    assert "pukul sepuluh waktu indonesia barat" in normalize_text_for_tts("Mulai 10.00 WIB", rules).lower()
    assert "pukul sembilan lewat tiga puluh waktu indonesia barat" in normalize_text_for_tts("09.30 WIB", rules).lower()
    assert "lima puluh persen" in normalize_text_for_tts("Diskon 50%", rules).lower()
    assert "sampai dengan" in normalize_text_for_tts("Senin s/d Sabtu", rules).lower()
    assert "whatsapp" in normalize_text_for_tts("Kirim via WA ya", rules).lower()
    assert "osi" in normalize_text_for_tts("Tes TOEFL iBT di OSEE pakai QRIS", rules).lower()
    assert "tufel ai bi ti" in normalize_text_for_tts("Tes TOEFL iBT di OSEE pakai QRIS", rules).lower()
    assert "kyu ris" in normalize_text_for_tts("Tes TOEFL iBT di OSEE pakai QRIS", rules).lower()
    phone_norm = normalize_text_for_tts("Hubungi 0812-3456-7890", rules).lower()
    assert "nol delapan satu dua" in phone_norm


@pytest.mark.asyncio
async def test_tts_generates_real_ogg_opus_audio_and_caches_and_purges(client: AsyncClient):
    headers = await _login_headers(client)
    boot = (await client.get("/api/v1/sync/bootstrap?since_version=0", headers=headers)).json()
    persona_id = boot["personas"][0]["id"]

    # First TTS call -> cache miss, generates real OGG Opus file via FFmpeg libopus
    r1 = await client.post(
        "/api/v1/voice/tts",
        headers=headers,
        json={"text": "Halo Kak, biaya tes TOEFL iBT di OSEE Rp 650rb tgl 12/12 jam 10.00 WIB.", "persona_id": persona_id},
    )
    assert r1.status_code == 200, r1.text
    d1 = r1.json()
    assert d1["cache_hit"] is False
    assert d1["mime_type"] == "audio/ogg"
    assert d1["duration_ms"] >= 300
    assert "enam ratus lima puluh ribu rupiah" in d1["normalized_text"].lower()

    # Download binary and verify real OggS + OpusHead headers (WhatsApp native voice format)
    r_bin = await client.get(d1["download_url"], headers=headers)
    assert r_bin.status_code == 200
    raw = r_bin.content
    assert raw[:4] == b"OggS", "Output is not a valid Ogg container!"
    assert b"OpusHead" in raw[:128], "Output is not encoded with Opus codec!"

    # Second identical call -> instant cache hit returning same audio_id
    r2 = await client.post(
        "/api/v1/voice/tts",
        headers=headers,
        json={"text": "Halo Kak, biaya tes TOEFL iBT di OSEE Rp 650rb tgl 12/12 jam 10.00 WIB.", "persona_id": persona_id},
    )
    assert r2.status_code == 200
    assert r2.json()["cache_hit"] is True
    assert r2.json()["audio_id"] == d1["audio_id"]

    # Expire the clip and verify TTL purge removes both DB row and disk file
    from pathlib import Path
    from app.db import get_session_factory
    from app.models import AudioClip, utcnow
    from app.voice.router import purge_expired_audio_clips

    async with get_session_factory()() as session:
        clip = (await session.execute(select(AudioClip).where(AudioClip.id == d1["audio_id"]))).scalar_one()
        clip_path = Path(clip.file_path)
        assert clip_path.exists()
        clip.expires_at = utcnow() - timedelta(minutes=5)
        await session.commit()

    purged = await purge_expired_audio_clips()
    assert purged == 1
    assert not clip_path.exists()


@pytest.mark.asyncio
async def test_stt_to_tts_cleans_fillers_and_outputs_ogg_opus(client: AsyncClient, monkeypatch: pytest.MonkeyPatch):
    headers = await _login_headers(client)
    boot = (await client.get("/api/v1/sync/bootstrap?since_version=0", headers=headers)).json()
    persona_id = boot["personas"][0]["id"]

    monkeypatch.setenv("STT_PROVIDER", "mock")
    from app.config import get_settings

    get_settings.cache_clear()

    r = await client.post(
        "/api/v1/voice/stt-to-tts",
        headers=headers,
        data={"persona_id": persona_id, "clean_fillers": "true"},
        files={"file": ("voice.m4a", b"FAKE_M4A_AUDIO_PAYLOAD_BYTES", "audio/mp4")},
    )
    assert r.status_code == 200, r.text
    body = r.json()
    assert "ehh" not in body["cleaned_transcript"].lower()
    assert "anu" not in body["cleaned_transcript"].lower()
    assert "650" in body["cleaned_transcript"]
    r_bin = await client.get(body["download_url"], headers=headers)
    assert r_bin.status_code == 200
    assert r_bin.content[:4] == b"OggS"
    assert b"OpusHead" in r_bin.content[:128]


@pytest.mark.asyncio
async def test_anychat_webhook_active_conversations_send_voice_and_track2_autoreply(client: AsyncClient):
    headers = await _login_headers(client)

    # 1. Wrong webhook secret MUST be rejected
    r_bad = await client.post(
        "/api/v1/webhooks/anychat",
        headers={"X-AnyChat-Secret": "wrong-secret"},
        json={"conversation_id": "conv_1", "contact_name": "Rina", "phone": "6281234567890", "message": "halo"},
    )
    assert r_bad.status_code == 401

    # 2. Valid inbound webhook populates Active Conversations (masked phone)
    r_in = await client.post(
        "/api/v1/webhooks/anychat",
        headers={"X-AnyChat-Secret": "test-anychat-secret"},
        json={
            "conversation_id": "conv_101",
            "contact_name": "Rina Putri",
            "phone": "6281234567890",
            "message": "kak biaya tes toefl itp brp ya?",
        },
    )
    assert r_in.status_code == 200, r_in.text

    r_convs = await client.get("/api/v1/integrations/anychat/conversations?limit=5", headers=headers)
    assert r_convs.status_code == 200
    convs = r_convs.json()["conversations"]
    assert len(convs) == 1
    assert convs[0]["external_conv_id"] == "conv_101"
    assert convs[0]["phone_masked"] == "62812****7890"

    # 3. Generate VN and send via Mode A Direct API (dry-run when live WA/AnyChat key unset)
    boot = (await client.get("/api/v1/sync/bootstrap?since_version=0", headers=headers)).json()
    persona_id = boot["personas"][0]["id"]
    tts_res = (
        await client.post(
            "/api/v1/voice/tts",
            headers=headers,
            json={"text": "Halo Kak Rina, biaya tes TOEFL ITP Rp 650rb ya.", "persona_id": persona_id},
        )
    ).json()

    r_send = await client.post(
        "/api/v1/integrations/anychat/send-voice",
        headers=headers,
        json={"audio_id": tts_res["audio_id"], "external_conv_id": "conv_101"},
    )
    assert r_send.status_code == 200, r_send.text
    assert r_send.json()["status"] in ("sent", "queued_dry_run")
    assert r_send.json()["voice_flag"] is True

    # 4. Track 2 Humanized Auto-Reply: High-confidence FAQ -> bubble split + voice URL
    r_auto = await client.post(
        "/api/v1/webhooks/anychat/auto-reply",
        headers={"X-AnyChat-Secret": "test-anychat-secret"},
        json={
            "conversation_id": "conv_101",
            "contact_name": "Rina Putri",
            "phone": "6281234567890",
            "message": "kak biaya tes toefl itp brp ya?",
            "include_voice": True,
        },
    )
    assert r_auto.status_code == 200, r_auto.text
    auto = r_auto.json()
    assert auto["action"] == "reply"
    assert 1 <= len(auto["bubbles"]) <= 3
    assert all(2 <= b["delay_seconds"] <= 5 for b in auto["bubbles"])
    assert auto["voice_note_url"] and auto["voice_note_url"].endswith(".ogg")

    # 5. Track 2 Strict Handover: Complaint -> MUST handover_to_human
    r_comp = await client.post(
        "/api/v1/webhooks/anychat/auto-reply",
        headers={"X-AnyChat-Secret": "test-anychat-secret"},
        json={
            "conversation_id": "conv_102",
            "contact_name": "Budi",
            "phone": "6281999888777",
            "message": "parah banget saya kecewa mau komplain minta ganti rugi ke manajer",
            "include_voice": False,
        },
    )
    assert r_comp.status_code == 200
    assert r_comp.json()["action"] == "handover_to_human"
    assert r_comp.json()["handover_reason"] == "complaint_or_escalation"

    # 6. Track 2 Strict Handover: Out-of-scope low confidence -> MUST handover_to_human
    r_oos = await client.post(
        "/api/v1/webhooks/anychat/auto-reply",
        headers={"X-AnyChat-Secret": "test-anychat-secret"},
        json={
            "conversation_id": "conv_103",
            "contact_name": "Sari",
            "phone": "6281777666555",
            "message": "apakah toko ini jual ayam geprek sambal matah pedas?",
            "include_voice": False,
        },
    )
    assert r_oos.status_code == 200
    assert r_oos.json()["action"] == "handover_to_human"
    assert r_oos.json()["handover_reason"] == "low_confidence"
