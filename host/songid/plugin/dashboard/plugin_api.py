"""songid dashboard API: GET /health and POST /identify.

POST /identify takes either a base64 WAV data URL (sound identification via Shazam)
or lyric words (Genius/Deezer), runs the songid helper CLI from the songid venv, and
returns its JSON as-is. Stdlib + fastapi only; the gateway process needs no new packages.
"""

from __future__ import annotations

import asyncio
import base64
import binascii
import json
import logging
import os
import subprocess
import tempfile
import time
from typing import Optional

from fastapi import APIRouter, HTTPException
from pydantic import BaseModel

log = logging.getLogger("songid")

router = APIRouter()

MAX_LYRICS_CHARS = 500
MAX_CLIP_BYTES = 5 * 1024 * 1024
WAV_MIME_TYPES = {"audio/wav", "audio/x-wav", "audio/wave"}
RUN_TIMEOUT = 30


def _paths():
    """Resolve the songid venv python and script at call time (SONGID_HOME is read per request)."""
    home = os.environ.get("SONGID_HOME", "/opt/data/tools/songid")
    return os.path.join(home, "venv", "bin", "python"), os.path.join(home, "songid.py")


def songid_available() -> bool:
    py, script = _paths()
    return os.path.exists(py) and os.path.exists(script)


async def _run_songid(args: list[str], stdin_text: Optional[str] = None) -> dict:
    """Run songid.py in the songid venv; return the parsed last stdout line (a dict).

    [stdin_text], when given, is piped to the child's stdin so the text (lyrics) never
    appears in the child's argv (`ps`, /proc/<pid>/cmdline).

    Raises on timeout, non-zero exit, unparsable output or a non-dict result.
    """
    py, script = _paths()
    proc = await asyncio.to_thread(
        subprocess.run,
        [py, script, *args, "--json"],
        input=stdin_text,
        capture_output=True,
        text=True,
        timeout=RUN_TIMEOUT,
    )
    line = None
    for candidate in reversed(proc.stdout.splitlines()):
        if candidate.strip():
            line = candidate
            break
    if proc.returncode != 0:
        raise RuntimeError("songid exited non-zero")
    if line is None:
        raise RuntimeError("songid produced no output")
    result = json.loads(line)
    if not isinstance(result, dict):
        raise ValueError("songid output is not an object")
    return result


class IdentifyRequest(BaseModel):
    data_url: Optional[str] = None
    mime_type: Optional[str] = None
    lyrics: Optional[str] = None

    model_config = {"extra": "ignore"}


@router.get("/health")
async def health():
    py, script = _paths()
    return {
        "ok": True,
        "audio": os.path.exists(py) and os.path.exists(script),
        "lyrics": os.path.exists(script),
    }


@router.post("/identify")
async def identify(req: IdentifyRequest):
    started = time.monotonic()
    has_audio = bool(req.data_url and req.data_url.strip())
    has_lyrics = bool(req.lyrics and req.lyrics.strip())
    if has_audio == has_lyrics:  # exactly one must be set
        raise HTTPException(400, "Invalid song identification request")

    path = "lyrics" if has_lyrics else "audio"
    nbytes = 0
    tmp_path = None
    try:
        if has_lyrics:
            text = req.lyrics.strip()
            if len(text) > MAX_LYRICS_CHARS:
                raise HTTPException(400, "Invalid song identification request")
            result = await _run_songid(["--lyrics-stdin"], stdin_text=text)
        else:
            data_url = req.data_url.strip()
            if not data_url.startswith("data:") or ";base64," not in data_url:
                raise HTTPException(400, "Invalid song identification request")
            encoded = data_url.split(";base64,", 1)[1]
            # Reject before decoding: an encoded payload longer than the base64 form of
            # MAX_CLIP_BYTES can only decode to more than MAX_CLIP_BYTES. The post-decode
            # check below stays as a second guard.
            if len(encoded) > 4 * ((MAX_CLIP_BYTES + 2) // 3):
                raise HTTPException(413, "Song clip is too large")
            try:
                raw = base64.b64decode(encoded, validate=True)
            except (binascii.Error, ValueError):
                raise HTTPException(400, "Invalid song identification request")
            if not raw:
                raise HTTPException(400, "Invalid song identification request")
            if len(raw) > MAX_CLIP_BYTES:
                raise HTTPException(413, "Song clip is too large")
            nbytes = len(raw)
            if (req.mime_type or "").strip().lower() not in WAV_MIME_TYPES:
                raise HTTPException(400, "Invalid song identification request")
            with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as f:
                f.write(raw)
                tmp_path = f.name
            result = await _run_songid(["--audio", tmp_path])
    except HTTPException:
        raise
    except subprocess.TimeoutExpired:
        log.info("songid path=%s outcome=timeout ms=%d bytes=%d", path, _ms(started), nbytes)
        raise HTTPException(504, "Song recognition timed out")
    except Exception:
        log.info("songid path=%s outcome=failure ms=%d bytes=%d", path, _ms(started), nbytes)
        raise HTTPException(502, "Song recognition failed")
    finally:
        if tmp_path is not None:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass

    if not isinstance(result, dict) or result.get("ok") is not True:
        log.info("songid path=%s outcome=failure ms=%d bytes=%d", path, _ms(started), nbytes)
        raise HTTPException(502, "Song recognition failed")

    match = result.get("match")
    source = match.get("source") if isinstance(match, dict) else None
    log.info(
        "songid path=%s outcome=ok source=%s ms=%d bytes=%d",
        path,
        source or "none",
        _ms(started),
        nbytes,
    )
    return result


def _ms(started: float) -> int:
    return int((time.monotonic() - started) * 1000)
