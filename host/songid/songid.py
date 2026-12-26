#!/usr/bin/env python3
"""songid - identify a song from a short audio clip (Shazam) or from lyric words (Genius/Deezer).

Usage:
    songid.py --audio FILE --json        # WAV / OGG / MP3 / ... clip
    songid.py --lyrics TEXT --json       # lyric words on the command line (manual use)
    songid.py --lyrics-stdin --json      # lyric words on stdin, so they never appear in argv

Exactly one of --audio / --lyrics / --lyrics-stdin must be given.

stdout is always exactly one JSON object on the last line:
    hit:     {"ok": true, "match": {"title": ..., "artist": ..., "album": ..., "year": ..., "source": ...}}
    no hit:  {"ok": true, "match": null}
    failure: {"ok": false, "error": "<fixed short words>"} + exit code 1

Anything diagnostic goes to stderr. shazamio is imported lazily so --lyrics and the
unit tests run on a plain python3.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import os
import re
import sys
import urllib.parse
import urllib.request

USER_AGENT = "hermes-voice-songid/0.1"
HTTP_TIMEOUT = 15
SHAZAM_TIMEOUT = 20
FIELD_CAP = 200
GENIUS_URL = "https://genius.com/api/search/multi?q="
DEEZER_URL = "https://api.deezer.com/search?q="


def _clean(value):
    """Whitespace-collapse a string (nbsp -> space), cap at FIELD_CAP chars; None if not a usable string."""
    if not isinstance(value, str):
        return None
    text = re.sub(r"\s+", " ", value.replace("\u00a0", " ")).strip()
    if not text:
        return None
    return text[:FIELD_CAP]


def _match(title, artist, album, year, source):
    return {"title": title, "artist": artist, "album": album, "year": year, "source": source}


# ---------------------------------------------------------------- Shazam (audio)


def parse_shazam(out):
    """Map a shazamio ``recognize`` result to the songid response. No match is not an error."""
    if not isinstance(out, dict):
        return {"ok": True, "match": None}
    matches = out.get("matches")
    track = out.get("track")
    if not matches or not isinstance(track, dict):
        return {"ok": True, "match": None}
    title = _clean(track.get("title"))
    if not title:
        return {"ok": True, "match": None}
    artist = _clean(track.get("subtitle"))
    album = year = None
    sections = track.get("sections") or []
    section = next((s for s in sections if isinstance(s, dict) and s.get("type") == "SONG"), None)
    if section is None:
        section = next((s for s in sections if isinstance(s, dict)), None)
    if section is not None:
        meta = {}
        for entry in section.get("metadata") or []:
            if isinstance(entry, dict) and entry.get("title"):
                meta[entry["title"]] = entry.get("text")
        album = _clean(meta.get("Album"))
        year = _clean(meta.get("Released"))
    return {"ok": True, "match": _match(title, artist, album, year, "shazam")}


def run_audio(path):
    if not os.path.isfile(path):
        return {"ok": False, "error": "audio file missing"}

    async def _recognize():
        from shazamio import Shazam  # lazy: --lyrics and the tests need no extra packages

        sh = Shazam()
        try:
            return await asyncio.wait_for(sh.recognize(path), SHAZAM_TIMEOUT)
        finally:
            await sh.close()

    try:
        out = asyncio.run(_recognize())
    except Exception as exc:  # timeout, network, decode: fixed words only on stdout
        print(f"songid: audio recognition error: {type(exc).__name__}", file=sys.stderr)
        return {"ok": False, "error": "recognition failed"}
    return parse_shazam(out)


# ---------------------------------------------------------------- lyrics (Genius / Deezer)


def _http_json(url):
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=HTTP_TIMEOUT) as resp:
        return json.loads(resp.read().decode("utf-8"))


def _genius_match(result):
    """Build a match from one Genius hit result, parsing full_title (nbsp-joined) as fallback."""
    if not isinstance(result, dict):
        return None
    title = _clean(result.get("title"))
    artist = _clean((result.get("primary_artist") or {}).get("name"))
    full = _clean(result.get("full_title"))
    if full and " by " in full and (not title or not artist):
        head, _, tail = full.rpartition(" by ")
        if not title:
            title = _clean(head)
        if not artist:
            artist = _clean(tail)
    if not title:
        return None
    return _match(title, artist, None, None, "genius")


def parse_genius(payload):
    """First type=='song' hit with index=='lyric' and matched_words>=3, else index=='song'
    and matched_words>=2; short fragments stay best effort and fall through."""
    if not isinstance(payload, dict):
        return None
    sections = (payload.get("response") or {}).get("sections") or []
    hits = []
    for section in sections:
        if not isinstance(section, dict):
            continue
        for hit in section.get("hits") or []:
            if isinstance(hit, dict) and hit.get("type") == "song":
                hits.append(hit)
    for hit in hits:
        if hit.get("index") == "lyric" and (hit.get("matched_words") or 0) >= 3:
            return _genius_match(hit.get("result"))
    for hit in hits:
        if hit.get("index") == "song" and (hit.get("matched_words") or 0) >= 2:
            return _genius_match(hit.get("result"))
    return None


_WORD = re.compile(r"[a-z0-9]+")
# Filler words that say nothing about which song it is (dropped from the Deezer evidence check).
_FILLER = frozenset({
    "that", "this", "with", "have", "from", "your", "what", "when", "they", "them", "then",
    "than", "there", "their", "about", "just", "like", "some", "were", "will", "would",
    "could", "should", "been", "being", "because", "over", "into", "only", "also", "very",
    "much", "more", "most", "song", "songs", "lyric", "lyrics", "music", "track",
})


def _title_words(text):
    """Lowercase content words (4+ chars, filler dropped) for the Deezer evidence check."""
    return {w for w in _WORD.findall(text.lower()) if len(w) >= 4 and w not in _FILLER}


def parse_deezer(payload, query=""):
    """First of the top 3 Deezer tracks that shares a real word with the query's title/artist.

    Deezer (and its search) answers almost any query with something, so without this check a
    garbled or nonsense lyric fragment would come back as a confident-looking random track.
    """
    if not isinstance(payload, dict):
        return None
    wanted = _title_words(query or "")
    if not wanted:
        return None
    data = payload.get("data") or []
    for track in data[:3]:
        if not isinstance(track, dict):
            continue
        title = _clean(track.get("title"))
        if not title:
            continue
        artist = _clean((track.get("artist") or {}).get("name"))
        if wanted & _title_words(f"{title} {artist or ''}"):
            return _match(title, artist, None, None, "deezer")
    return None


def _normalise_query(text):
    q = re.sub(r"\s+", " ", text.replace("\u00a0", " ")).strip()
    q = q.strip("\"'").strip()
    return q


def run_lyrics(text):
    q = _normalise_query(text)
    genius_failed = deezer_failed = False
    try:
        match = parse_genius(_http_json(GENIUS_URL + urllib.parse.quote(q)))
        if match:
            return {"ok": True, "match": match}
    except Exception as exc:
        genius_failed = True
        print(f"songid: genius lookup error: {type(exc).__name__}", file=sys.stderr)
    try:
        match = parse_deezer(_http_json(DEEZER_URL + urllib.parse.quote(q) + "&limit=3"), q)
        return {"ok": True, "match": match}
    except Exception as exc:
        deezer_failed = True
        print(f"songid: deezer lookup error: {type(exc).__name__}", file=sys.stderr)
    if genius_failed and deezer_failed:
        return {"ok": False, "error": "lyrics lookup failed"}
    return {"ok": True, "match": None}


# ---------------------------------------------------------------- CLI


def main(argv=None):
    parser = argparse.ArgumentParser(
        prog="songid.py",
        description="Identify a song from an audio clip or lyric words; prints one JSON object.",
    )
    parser.add_argument("--audio", metavar="FILE", help="audio clip file (WAV/OGG/MP3/...)")
    parser.add_argument("--lyrics", metavar="TEXT", help="lyric words")
    parser.add_argument(
        "--lyrics-stdin",
        action="store_true",
        help="read the lyric words from stdin instead (keeps them out of the process command line)",
    )
    parser.add_argument("--json", action="store_true", help="accepted; stdout is always one JSON object")
    args = parser.parse_args(argv)
    sources = ((1 if args.audio is not None else 0) + (1 if args.lyrics is not None else 0) +
               (1 if args.lyrics_stdin else 0))
    if sources != 1:  # exactly one of the three
        result = {"ok": False, "error": "bad arguments"}
    elif args.audio is not None:
        result = run_audio(args.audio)
    elif args.lyrics_stdin:
        text = sys.stdin.read()
        result = run_lyrics(text) if text.strip() else {"ok": False, "error": "bad arguments"}
    else:
        result = run_lyrics(args.lyrics)
    print(json.dumps(result, ensure_ascii=False))
    return 0 if result.get("ok") else 1


if __name__ == "__main__":
    sys.exit(main())
