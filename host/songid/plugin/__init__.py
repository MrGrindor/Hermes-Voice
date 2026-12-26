"""songid Hermes plugin: the identify_song agent tool (lyrics only).

Sound identification goes through the dashboard API (POST /api/plugins/songid/identify);
this tool lets the agent answer "what song has the lyrics ..." from Genius/Deezer. The
subprocess runner is shared with dashboard/plugin_api.py, loaded here by path the way other plugins load siblings. No file paths are ever accepted from the
agent - an LLM must not make the host read arbitrary files into a third party.
"""

from __future__ import annotations

import importlib.util
import json
import sys
from pathlib import Path

MAX_LYRICS_CHARS = 500

TOOL_DESCRIPTION = (
    "Identify a song from lyric words. Call this whenever the user asks which song certain "
    "lyrics are from (quoted, sung or misheard); pass the words they said verbatim if possible. "
    "Do not answer from memory. A result with \"match\": null means no match was found - say the "
    "song is unknown. Otherwise finish the user's request in words using the returned title and "
    "artist."
)


def _load_dashboard_api():
    """Load the sibling dashboard/plugin_api.py by path (core imports plugin_api.py standalone)."""
    name = f"{__name__}._dashboard_plugin_api"
    if name in sys.modules:
        return sys.modules[name]
    path = Path(__file__).resolve().parent / "dashboard" / "plugin_api.py"
    spec = importlib.util.spec_from_file_location(name, path)
    if spec is None or spec.loader is None:
        raise ImportError(f"cannot load plugin_api.py from {path}")
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    try:
        spec.loader.exec_module(module)
    except Exception:
        sys.modules.pop(name, None)
        raise
    return module


_api = _load_dashboard_api()


def _songid_ready() -> bool:
    return _api.songid_available()


def register(ctx):
    async def identify_song(args, **kwargs):
        lyrics = (args or {}).get("lyrics")
        if not isinstance(lyrics, str):
            lyrics = ""
        lyrics = lyrics.strip()[:MAX_LYRICS_CHARS]
        if not lyrics:
            return json.dumps({"ok": False, "error": "no lyrics"}, ensure_ascii=False)
        try:
            result = await _api._run_songid(["--lyrics-stdin"], stdin_text=lyrics)
        except Exception:
            return json.dumps({"ok": False, "error": "unavailable"}, ensure_ascii=False)
        if not isinstance(result, dict) or result.get("ok") is not True:
            return json.dumps({"ok": False, "error": "unavailable"}, ensure_ascii=False)
        return json.dumps(result, ensure_ascii=False)

    ctx.register_tool(
        name="identify_song",
        toolset="songid",
        schema={
            "name": "identify_song",
            "description": TOOL_DESCRIPTION,
            "parameters": {
                "type": "object",
                "properties": {
                    "lyrics": {
                        "type": "string",
                        "description": "the lyric words the user said or sang, verbatim if possible",
                    }
                },
                "required": ["lyrics"],
                "additionalProperties": False,
            },
        },
        handler=identify_song,
        is_async=True,
        check_fn=_songid_ready,
        description=TOOL_DESCRIPTION,
    )


__all__ = ["register"]
