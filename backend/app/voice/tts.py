"""Pluggable TTS providers: Azure Speech F0/S0 (primary prod), ElevenLabs Flash v2.5, Edge-TTS (zero-key), and mock_tone (unit tests)."""
from __future__ import annotations

import math
import struct
import wave
from pathlib import Path
from xml.sax.saxutils import escape as xml_escape

import httpx

from app.config import get_settings


def _generate_mock_wav(dst_wav: Path, text: str) -> None:
    """Generate a clean 0.6s–2.0s sine-wave WAV scaled by text length for offline FFmpeg tests."""
    sample_rate = 16000
    dur_s = min(2.0, max(0.6, len(text) * 0.012))
    n_samples = int(sample_rate * dur_s)
    freq = 440.0
    with wave.open(str(dst_wav), "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        frames = bytearray()
        for i in range(n_samples):
            val = int(12000 * math.sin(2.0 * math.pi * freq * (i / sample_rate)))
            frames.extend(struct.pack("<h", val))
        wf.writeframes(bytes(frames))


async def _synthesize_azure(
    text: str,
    voice_id: str,
    speaking_rate: str,
    pitch: str,
    dst_raw: Path,
) -> Path:
    settings = get_settings()
    if not settings.azure_speech_key:
        raise RuntimeError("AZURE_SPEECH_KEY_MISSING")
    region = settings.azure_speech_region
    url = f"https://{region}.tts.speech.microsoft.com/cognitiveservices/v1"
    ssml = (
        "<speak version='1.0' xml:lang='id-ID'>"
        f"<voice name='{xml_escape(voice_id)}'>"
        f"<prosody rate='{xml_escape(speaking_rate)}' pitch='{xml_escape(pitch)}'>"
        f"{xml_escape(text)}"
        "</prosody></voice></speak>"
    )
    headers = {
        "Ocp-Apim-Subscription-Key": settings.azure_speech_key,
        "Content-Type": "application/ssml+xml",
        "X-Microsoft-OutputFormat": "audio-24khz-48kbitrate-mono-mp3",
        "User-Agent": "SmartCSKeyboardOSEE/1.0",
    }
    async with httpx.AsyncClient(timeout=20.0) as client:
        resp = await client.post(url, content=ssml.encode("utf-8"), headers=headers)
        resp.raise_for_status()
        out = dst_raw.with_suffix(".mp3")
        out.write_bytes(resp.content)
        return out


async def _synthesize_elevenlabs(text: str, voice_id: str, dst_raw: Path) -> Path:
    settings = get_settings()
    if not settings.elevenlabs_api_key:
        raise RuntimeError("ELEVENLABS_API_KEY_MISSING")
    url = f"https://api.elevenlabs.io/v1/text-to-speech/{voice_id}"
    headers = {
        "xi-api-key": settings.elevenlabs_api_key,
        "Accept": "audio/mpeg",
        "Content-Type": "application/json",
    }
    payload = {
        "text": text,
        "model_id": settings.elevenlabs_model_id,
        "voice_settings": {"stability": 0.48, "similarity_boost": 0.78},
    }
    async with httpx.AsyncClient(timeout=25.0) as client:
        resp = await client.post(url, json=payload, headers=headers)
        resp.raise_for_status()
        out = dst_raw.with_suffix(".mp3")
        out.write_bytes(resp.content)
        return out


async def _synthesize_edge(
    text: str,
    voice_id: str,
    speaking_rate: str,
    pitch: str,
    dst_raw: Path,
) -> Path:
    import edge_tts

    out = dst_raw.with_suffix(".mp3")
    comm = edge_tts.Communicate(text=text, voice=voice_id, rate=speaking_rate, pitch=pitch)
    await comm.save(str(out))
    return out


async def synthesize_raw_audio(
    text: str,
    provider: str,
    voice_id: str,
    speaking_rate: str,
    pitch: str,
    tmp_stem: Path,
) -> tuple[Path, str]:
    """Synthesize raw audio file (mp3/wav) and return (file_path, effective_provider)."""
    settings = get_settings()
    # Allow test/global override to mock_tone without mutating DB personas
    effective = settings.tts_provider.lower() if settings.tts_provider.lower() == "mock_tone" else provider.lower()

    if effective == "mock_tone":
        wav_path = tmp_stem.with_suffix(".wav")
        _generate_mock_wav(wav_path, text)
        return wav_path, "mock_tone"

    if effective == "azure" and settings.azure_speech_key:
        return await _synthesize_azure(text, voice_id, speaking_rate, pitch, tmp_stem), "azure"

    if effective == "elevenlabs" and settings.elevenlabs_api_key:
        return await _synthesize_elevenlabs(text, voice_id, tmp_stem), "elevenlabs"

    # Zero-key live neural voice fallback (Edge-TTS id-ID-GadisNeural / ArdiNeural)
    return await _synthesize_edge(text, voice_id, speaking_rate, pitch, tmp_stem), "edge"
