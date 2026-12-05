"""FFmpeg OGG Opus transcoder producing WhatsApp-native voice note audio (48kHz mono libopus)."""
from __future__ import annotations

import os
import re
import shutil
import subprocess
from pathlib import Path

from app.config import get_settings

_DURATION_RE = re.compile(r"Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)")


def resolve_ffmpeg_binary() -> str:
    settings = get_settings()
    if settings.ffmpeg_bin and os.path.exists(settings.ffmpeg_bin):
        return settings.ffmpeg_bin
    try:
        import imageio_ffmpeg

        exe = imageio_ffmpeg.get_ffmpeg_exe()
        if exe and os.path.exists(exe):
            return exe
    except Exception:
        pass
    found = shutil.which("ffmpeg")
    if found:
        return found
    raise RuntimeError("FFMPEG_NOT_FOUND: install ffmpeg or imageio-ffmpeg with libopus support")


def transcode_to_ogg_opus(src_path: Path, dst_path: Path) -> int:
    """Transcode audio file to WhatsApp-native OGG Opus (48kHz mono 24kbps voip) and return duration_ms."""
    ffmpeg = resolve_ffmpeg_binary()
    dst_path.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        ffmpeg,
        "-y",
        "-i",
        str(src_path),
        "-vn",
        "-ac",
        "1",
        "-ar",
        "48000",
        "-c:a",
        "libopus",
        "-b:a",
        "24k",
        "-application",
        "voip",
        str(dst_path),
    ]
    proc = subprocess.run(
        cmd,
        capture_output=True,
        text=True,
        timeout=30,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    if proc.returncode != 0 or not dst_path.exists() or dst_path.stat().st_size == 0:
        raise RuntimeError(f"FFMPEG_TRANSCODE_FAILED: {proc.stderr[-400:]}")

    return probe_duration_ms(dst_path)


def probe_duration_ms(audio_path: Path) -> int:
    """Measure audio duration in milliseconds via ffmpeg -i stderr parsing."""
    ffmpeg = resolve_ffmpeg_binary()
    proc = subprocess.run(
        [ffmpeg, "-i", str(audio_path)],
        capture_output=True,
        text=True,
        timeout=15,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    m = _DURATION_RE.search(proc.stderr or "")
    if not m:
        return 1000
    h, mn, sec = int(m.group(1)), int(m.group(2)), float(m.group(3))
    return max(100, int(round((h * 3600 + mn * 60 + sec) * 1000)))
