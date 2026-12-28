"""Unit tests for the songid Hermes plugin: dashboard/plugin_api.py routes and the
identify_song agent tool in __init__.py. Run with a python that has fastapi + httpx,
e.g. <hermes-install>/.venv/bin/python -m unittest discover -s host/songid/tests -v
(fastapi/httpx are not installed into any project venv)."""

import asyncio
import base64
import importlib.util
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SONGID_DIR = Path(__file__).resolve().parent.parent
API_PATH = SONGID_DIR / "plugin" / "dashboard" / "plugin_api.py"
INIT_PATH = SONGID_DIR / "plugin" / "__init__.py"


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[name] = module
    spec.loader.exec_module(module)
    return module


api = load_module("songid_plugin_api_under_test", API_PATH)

from fastapi import FastAPI  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402

MATCH = {
    "title": "Example Song",
    "artist": "Example Artist",
    "album": "Example Album",
    "year": "1978",
    "source": "shazam",
}
OK_AUDIO = {"ok": True, "match": MATCH}
OK_LYRICS = {"ok": True, "match": {**MATCH, "album": None, "year": None, "source": "genius"}}
NO_MATCH = {"ok": True, "match": None}


class PluginApiTest(unittest.TestCase):
    def setUp(self):
        self._orig_run = api._run_songid
        self._orig_env = os.environ.get("SONGID_HOME")
        app = FastAPI()
        app.include_router(api.router)
        self.client_ctx = TestClient(app)
        self.client = self.client_ctx.__enter__()
        self.addCleanup(self.client_ctx.__exit__, None, None, None)
        self.addCleanup(self._restore)

    def _restore(self):
        api._run_songid = self._orig_run
        if self._orig_env is None:
            os.environ.pop("SONGID_HOME", None)
        else:
            os.environ["SONGID_HOME"] = self._orig_env

    def fake_runner(self, result=None, exc=None):
        calls = []
        self.stdin_calls = []

        async def fake(args, stdin_text=None):
            calls.append(list(args))
            self.stdin_calls.append(stdin_text)
            if exc is not None:
                raise exc
            return result

        api._run_songid = fake
        return calls

    # ---- POST /identify: lyrics ----

    def test_lyrics_ok(self):
        calls = self.fake_runner(result=OK_LYRICS)
        r = self.client.post("/identify", json={"lyrics": "at first I was afraid"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json(), OK_LYRICS)
        # The words go via stdin, never into the child's argv.
        self.assertEqual(calls, [["--lyrics-stdin"]])
        self.assertEqual(self.stdin_calls, ["at first I was afraid"])
        self.assertNotIn("at first I was afraid", json.dumps(calls))

    def test_lyrics_no_match_passes_through(self):
        self.fake_runner(result=NO_MATCH)
        r = self.client.post("/identify", json={"lyrics": "zzz qqq"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json(), {"ok": True, "match": None})

    def test_lyrics_too_long_400(self):
        self.fake_runner(result=OK_LYRICS)
        r = self.client.post("/identify", json={"lyrics": "x" * 501})
        self.assertEqual(r.status_code, 400)

    # ---- POST /identify: audio ----

    def test_audio_ok_and_temp_file_removed(self):
        raw = b"RIFF" + b"\x00" * 100
        data_url = "data:audio/wav;base64," + base64.b64encode(raw).decode()
        seen = {}

        async def fake(args, stdin_text=None):
            seen["args"] = list(args)
            seen["stdin"] = stdin_text
            seen["exists_during_run"] = os.path.exists(args[1])
            return OK_AUDIO

        api._run_songid = fake
        r = self.client.post("/identify", json={"data_url": data_url, "mime_type": "audio/wav"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json(), OK_AUDIO)
        self.assertEqual(seen["args"][0], "--audio")
        self.assertIsNone(seen["stdin"])
        self.assertTrue(seen["exists_during_run"])
        self.assertFalse(os.path.exists(seen["args"][1]), "temp wav must be unlinked after the run")

    def test_audio_temp_file_removed_on_runner_failure(self):
        raw = b"RIFF" + b"\x00" * 10
        data_url = "data:audio/wav;base64," + base64.b64encode(raw).decode()
        seen = {}

        async def fake(args, stdin_text=None):
            seen["path"] = args[1]
            raise RuntimeError("boom")

        api._run_songid = fake
        r = self.client.post("/identify", json={"data_url": data_url, "mime_type": "audio/wav"})
        self.assertEqual(r.status_code, 502)
        self.assertFalse(os.path.exists(seen["path"]))

    def test_both_fields_400(self):
        data_url = "data:audio/wav;base64," + base64.b64encode(b"x").decode()
        r = self.client.post("/identify", json={"data_url": data_url, "mime_type": "audio/wav", "lyrics": "words"})
        self.assertEqual(r.status_code, 400)

    def test_neither_field_400(self):
        self.assertEqual(self.client.post("/identify", json={}).status_code, 400)
        self.assertEqual(self.client.post("/identify", json={"lyrics": "   "}).status_code, 400)

    def test_oversize_clip_413(self):
        raw = b"\x00" * (5 * 1024 * 1024 + 1)
        data_url = "data:audio/wav;base64," + base64.b64encode(raw).decode()
        r = self.client.post("/identify", json={"data_url": data_url, "mime_type": "audio/wav"})
        self.assertEqual(r.status_code, 413)
        self.assertEqual(r.json()["detail"], "Song clip is too large")

    def test_oversize_encoded_payload_413_before_decode(self):
        calls = self.fake_runner(result=OK_AUDIO)
        max_encoded = 4 * ((api.MAX_CLIP_BYTES + 2) // 3)
        # Deliberately invalid base64: if the route decoded first this would be a 400;
        # the encoded-size gate must fire first, with the 413, and nothing runs.
        payload = "!" * (max_encoded + 1)
        r = self.client.post(
            "/identify",
            json={"data_url": "data:audio/wav;base64," + payload, "mime_type": "audio/wav"},
        )
        self.assertEqual(r.status_code, 413)
        self.assertEqual(r.json()["detail"], "Song clip is too large")
        self.assertEqual(calls, [])

    def test_clip_at_exactly_max_bytes_passes_the_encoded_bound(self):
        calls = self.fake_runner(result=OK_AUDIO)
        raw = b"\x00" * api.MAX_CLIP_BYTES
        encoded = base64.b64encode(raw).decode()
        # Exactly at the bound (padding included) is accepted by the pre-decode gate.
        self.assertEqual(len(encoded), 4 * ((api.MAX_CLIP_BYTES + 2) // 3))
        data_url = "data:audio/wav;base64," + encoded
        r = self.client.post("/identify", json={"data_url": data_url, "mime_type": "audio/wav"})
        self.assertEqual(r.status_code, 200)
        self.assertEqual(r.json(), OK_AUDIO)
        self.assertEqual(len(calls), 1)
        self.assertEqual(calls[0][0], "--audio")

    def test_wrong_mime_400(self):
        data_url = "data:audio/wav;base64," + base64.b64encode(b"RIFF").decode()
        for mime in ("audio/mpeg", "audio/ogg", None, ""):
            r = self.client.post("/identify", json={"data_url": data_url, "mime_type": mime})
            self.assertEqual(r.status_code, 400, mime)

    def test_accepted_wav_mimes(self):
        self.fake_runner(result=OK_AUDIO)
        raw = b"RIFF"
        data_url = "data:audio/wav;base64," + base64.b64encode(raw).decode()
        for mime in ("audio/wav", "audio/x-wav", "audio/wave", "audio/WAV"):
            r = self.client.post("/identify", json={"data_url": data_url, "mime_type": mime})
            self.assertEqual(r.status_code, 200, mime)

    def test_bad_data_url_400(self):
        for data_url in ("http://x/y.wav", "data:audio/wav;base64", "data:;base64,", "data:audio/wav;base64,!!!notb64!!!"):
            r = self.client.post("/identify", json={"data_url": data_url, "mime_type": "audio/wav"})
            self.assertEqual(r.status_code, 400, data_url)

    # ---- runner outcomes ----

    def test_runner_timeout_504(self):
        self.fake_runner(exc=subprocess.TimeoutExpired(cmd="songid", timeout=30))
        r = self.client.post("/identify", json={"lyrics": "words"})
        self.assertEqual(r.status_code, 504)
        self.assertEqual(r.json()["detail"], "Song recognition timed out")

    def test_runner_ok_false_502(self):
        self.fake_runner(result={"ok": False, "error": "recognition failed"})
        r = self.client.post("/identify", json={"lyrics": "words"})
        self.assertEqual(r.status_code, 502)
        self.assertEqual(r.json()["detail"], "Song recognition failed")
        self.assertNotIn("recognition failed", r.text.replace("Song recognition failed", ""))

    def test_runner_garbage_502(self):
        self.fake_runner(result="not a dict")
        self.assertEqual(self.client.post("/identify", json={"lyrics": "w"}).status_code, 502)

    def test_runner_exception_502(self):
        self.fake_runner(exc=RuntimeError("secret detail http://x"))
        r = self.client.post("/identify", json={"lyrics": "w"})
        self.assertEqual(r.status_code, 502)
        self.assertNotIn("secret detail", r.text)
        self.assertNotIn("http://x", r.text)

    # ---- GET /health ----

    def test_health_tracks_songid_home(self):
        with tempfile.TemporaryDirectory() as tmp:
            os.environ["SONGID_HOME"] = tmp
            r = self.client.get("/health")
            self.assertEqual(r.status_code, 200)
            self.assertEqual(r.json(), {"ok": True, "audio": False, "lyrics": False})

            script = os.path.join(tmp, "songid.py")
            Path(script).write_text("#")
            self.assertEqual(self.client.get("/health").json(), {"ok": True, "audio": False, "lyrics": True})

            py = os.path.join(tmp, "venv", "bin", "python")
            os.makedirs(os.path.dirname(py))
            Path(py).write_text("#!")
            self.assertEqual(self.client.get("/health").json(), {"ok": True, "audio": True, "lyrics": True})

            os.unlink(py)
            self.assertEqual(self.client.get("/health").json(), {"ok": True, "audio": False, "lyrics": True})


class FakeCtx:
    def __init__(self):
        self.calls = []

    def register_tool(self, **kwargs):
        self.calls.append(kwargs)


class IdentifySongToolTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.init = load_module("songid_plugin_init_under_test", INIT_PATH)

    def setUp(self):
        self._orig_run = self.init._api._run_songid
        self.addCleanup(self._restore)

    def _restore(self):
        self.init._api._run_songid = self._orig_run

    def register(self):
        ctx = FakeCtx()
        self.init.register(ctx)
        self.assertEqual(len(ctx.calls), 1)
        return ctx.calls[0]

    def fake_runner(self, result=None, exc=None):
        calls = []
        self.stdin_calls = []

        async def fake(args, stdin_text=None):
            calls.append(list(args))
            self.stdin_calls.append(stdin_text)
            if exc is not None:
                raise exc
            return result

        self.init._api._run_songid = fake
        return calls

    def test_registration_shape(self):
        reg = self.register()
        self.assertEqual(reg["name"], "identify_song")
        self.assertEqual(reg["toolset"], "songid")
        self.assertTrue(reg["is_async"])
        self.assertTrue(callable(reg["check_fn"]))
        schema = reg["schema"]
        self.assertEqual(schema["name"], "identify_song")
        params = schema["parameters"]
        self.assertEqual(params["required"], ["lyrics"])
        self.assertEqual(params["properties"]["lyrics"]["type"], "string")
        self.assertFalse(params["additionalProperties"])
        self.assertIn("lyrics", reg["description"].lower())

    def test_handler_returns_match_json(self):
        reg = self.register()
        calls = self.fake_runner(result=OK_LYRICS)
        out = asyncio.run(reg["handler"]({"lyrics": "at first I was afraid, I was petrified"}))
        self.assertEqual(json.loads(out), OK_LYRICS)
        self.assertEqual(calls, [["--lyrics-stdin"]])
        self.assertEqual(self.stdin_calls, ["at first I was afraid, I was petrified"])
        self.assertNotIn("petrified", json.dumps(calls))

    def test_handler_clamps_to_500_chars(self):
        reg = self.register()
        calls = self.fake_runner(result=OK_LYRICS)
        asyncio.run(reg["handler"]({"lyrics": "a" * 600}))
        self.assertEqual(calls, [["--lyrics-stdin"]])
        self.assertEqual(len(self.stdin_calls[0]), 500)

    def test_handler_empty_lyrics(self):
        reg = self.register()
        for args in ({"lyrics": "   "}, {"lyrics": ""}, {}, {"lyrics": 42}):
            out = asyncio.run(reg["handler"](args))
            self.assertEqual(json.loads(out), {"ok": False, "error": "no lyrics"})

    def test_handler_failure_is_unavailable(self):
        reg = self.register()
        self.fake_runner(exc=RuntimeError("boom"))
        out = asyncio.run(reg["handler"]({"lyrics": "words"}))
        self.assertEqual(json.loads(out), {"ok": False, "error": "unavailable"})
        self.fake_runner(result={"ok": False, "error": "recognition failed"})
        out = asyncio.run(reg["handler"]({"lyrics": "words"}))
        self.assertEqual(json.loads(out), {"ok": False, "error": "unavailable"})

    def test_check_fn_tracks_songid_home(self):
        reg = self.register()
        with tempfile.TemporaryDirectory() as tmp:
            os.environ["SONGID_HOME"] = tmp
            try:
                self.assertFalse(reg["check_fn"]())
                py = os.path.join(tmp, "venv", "bin", "python")
                os.makedirs(os.path.dirname(py))
                Path(py).write_text("#!")
                Path(os.path.join(tmp, "songid.py")).write_text("#")
                self.assertTrue(reg["check_fn"]())
            finally:
                os.environ.pop("SONGID_HOME", None)


if __name__ == "__main__":
    unittest.main()
