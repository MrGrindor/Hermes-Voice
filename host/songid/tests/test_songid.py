"""Unit tests for host/songid/songid.py (stdlib only; shazamio is imported lazily)."""

import importlib.util
import io
import json
import sys
import unittest
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch

SONGID_PY = Path(__file__).resolve().parent.parent / "songid.py"

spec = importlib.util.spec_from_file_location("songid_under_test", SONGID_PY)
songid = importlib.util.module_from_spec(spec)
spec.loader.exec_module(songid)

EXAMPLE_RESULT = {
    "title": "Example Song",
    "full_title": "Example Song by Example Artist",
    "primary_artist": {"name": "Example Artist"},
    "url": "https://genius.com/Example-artist-example-song-lyrics",
}


def shazam_hit():
    return {
        "matches": [{"id": "abc", "offsetSeconds": 3.2}],
        "track": {
            "title": "Example Song",
            "subtitle": "Example Artist",
            "url": "https://www.shazam.com/track/123",
            "key": "123",
            "isrc": "USRC17800782",
            "sections": [
                {"type": "VIDEO", "metadata": []},
                {
                    "type": "SONG",
                    "metadata": [
                        {"title": "Album", "text": "Example Album"},
                        {"title": "Released", "text": "1978"},
                    ],
                },
            ],
        },
    }


def genius_hit(index, matched_words, result, hit_type="song"):
    return {"type": hit_type, "index": index, "matched_words": matched_words, "result": result}


def genius_payload(*hits):
    return {"response": {"sections": [{"type": "song", "hits": list(hits)}]}}


class FakeHttp:
    """Routes by URL prefix; values may be payloads or exceptions."""

    def __init__(self, genius=None, deezer=None):
        self.genius = genius
        self.deezer = deezer
        self.calls = []

    def __call__(self, url):
        self.calls.append(url)
        if url.startswith("https://genius.com/"):
            if isinstance(self.genius, Exception):
                raise self.genius
            return self.genius
        if isinstance(self.deezer, Exception):
            raise self.deezer
        return self.deezer


class ParseShazamTest(unittest.TestCase):
    def test_hit_with_album_and_year(self):
        result = songid.parse_shazam(shazam_hit())
        self.assertEqual(
            result,
            {
                "ok": True,
                "match": {
                    "title": "Example Song",
                    "artist": "Example Artist",
                    "album": "Example Album",  # nbsp in the fixture became a space
                    "year": "1978",
                    "source": "shazam",
                },
            },
        )

    def test_long_fields_capped_at_200(self):
        out = shazam_hit()
        out["track"]["title"] = "t" * 300
        out["track"]["subtitle"] = "a" * 250
        match = songid.parse_shazam(out)["match"]
        self.assertEqual(len(match["title"]), 200)
        self.assertEqual(len(match["artist"]), 200)

    def test_no_match_is_not_an_error(self):
        self.assertEqual(songid.parse_shazam({"matches": [], "retryms": 12000}), {"ok": True, "match": None})

    def test_matches_without_track_is_no_match(self):
        self.assertEqual(songid.parse_shazam({"matches": [{"id": "x"}]}), {"ok": True, "match": None})

    def test_empty_title_is_no_match(self):
        out = shazam_hit()
        out["track"]["title"] = "   "
        self.assertEqual(songid.parse_shazam(out), {"ok": True, "match": None})

    def test_missing_metadata_gives_nulls(self):
        out = shazam_hit()
        out["track"]["sections"] = [{"type": "SONG"}]
        match = songid.parse_shazam(out)["match"]
        self.assertIsNone(match["album"])
        self.assertIsNone(match["year"])
        self.assertEqual(match["title"], "Example Song")

    def test_no_sections_gives_nulls(self):
        out = shazam_hit()
        del out["track"]["sections"]
        match = songid.parse_shazam(out)["match"]
        self.assertIsNone(match["album"])
        self.assertIsNone(match["year"])

    def test_non_song_section_used_as_fallback(self):
        out = shazam_hit()
        out["track"]["sections"] = [
            {"type": "OTHER", "metadata": [{"title": "Album", "text": "X"}, {"title": "Released", "text": "2000"}]}
        ]
        match = songid.parse_shazam(out)["match"]
        self.assertEqual(match["album"], "X")
        self.assertEqual(match["year"], "2000")


class ParseGeniusDeezerTest(unittest.TestCase):
    def test_lyric_hit_preferred_over_song_hit(self):
        payload = genius_payload(
            genius_hit("song", 5, {"title": "Wrong Song", "primary_artist": {"name": "Someone"}}),
            genius_hit("lyric", 4, EXAMPLE_RESULT),
        )
        match = songid.parse_genius(payload)
        self.assertEqual(match["title"], "Example Song")
        self.assertEqual(match["artist"], "Example Artist")
        self.assertEqual(match["source"], "genius")
        self.assertIsNone(match["album"])
        self.assertIsNone(match["year"])

    def test_song_only_hit(self):
        payload = genius_payload(genius_hit("song", 2, EXAMPLE_RESULT))
        self.assertEqual(songid.parse_genius(payload)["title"], "Example Song")

    def test_low_matched_words_fall_through(self):
        payload = genius_payload(
            genius_hit("lyric", 2, EXAMPLE_RESULT),  # < 3: not enough
            genius_hit("song", 1, EXAMPLE_RESULT),   # < 2: not enough
        )
        self.assertIsNone(songid.parse_genius(payload))

    def test_non_song_type_hits_ignored(self):
        payload = genius_payload(genius_hit("lyric", 9, EXAMPLE_RESULT, hit_type="artist"))
        self.assertIsNone(songid.parse_genius(payload))

    def test_full_title_parsing_with_nbsp(self):
        result = {"full_title": "Example Song by Example Artist"}
        payload = genius_payload(genius_hit("lyric", 5, result))
        match = songid.parse_genius(payload)
        self.assertEqual(match["title"], "Example Song")
        self.assertEqual(match["artist"], "Example Artist")

    def test_full_title_fallback_only_for_missing_fields(self):
        result = {"title": "Keep", "full_title": "Other by Someone", "primary_artist": {"name": "Real Artist"}}
        payload = genius_payload(genius_hit("song", 3, result))
        match = songid.parse_genius(payload)
        self.assertEqual(match["title"], "Keep")
        self.assertEqual(match["artist"], "Real Artist")

    def test_deezer_first_track_with_word_overlap(self):
        payload = {"data": [{"title": "Example Song", "artist": {"name": "Example Artist"}}]}
        match = songid.parse_deezer(payload, "example song example artist")
        self.assertEqual(match, {"title": "Example Song", "artist": "Example Artist", "album": None, "year": None, "source": "deezer"})

    def test_deezer_without_overlap_is_not_a_match(self):
        payload = {"data": [{"title": "I am not a Lyricist", "artist": {"name": "Baby Keem"}}]}
        self.assertIsNone(songid.parse_deezer(payload, "zzzz qqqq not a lyric"))
        self.assertIsNone(songid.parse_deezer(payload))  # no query -> no evidence

    def test_deezer_scans_top_three_for_overlap(self):
        payload = {"data": [
            {"title": "Unrelated", "artist": {"name": "Nobody"}},
            {"title": "Light My Fire", "artist": {"name": "The Doors"}},
        ]}
        match = songid.parse_deezer(payload, "yeah baby light my fire")
        self.assertEqual(match["title"], "Light My Fire")
        self.assertEqual(match["artist"], "The Doors")

    def test_deezer_empty(self):
        self.assertIsNone(songid.parse_deezer({"data": []}, "some words"))
        self.assertIsNone(songid.parse_deezer({}, "some words"))


class RunLyricsTest(unittest.TestCase):
    def test_genius_hit_short_circuits_deezer(self):
        fake = FakeHttp(genius=genius_payload(genius_hit("lyric", 6, EXAMPLE_RESULT)), deezer=RuntimeError("must not be called"))
        with patch.object(songid, "_http_json", fake):
            result = songid.run_lyrics("at first I was afraid, I was petrified")
        self.assertEqual(result["ok"], True)
        self.assertEqual(result["match"]["title"], "Example Song")
        self.assertEqual(result["match"]["source"], "genius")
        self.assertEqual(len(fake.calls), 1)
        self.assertTrue(fake.calls[0].startswith("https://genius.com/api/search/multi?q="))

    def test_deezer_fallback_when_genius_empty(self):
        fake = FakeHttp(genius=genius_payload(), deezer={"data": [{"title": "Some Words", "artist": {"name": "Singer"}}]})
        with patch.object(songid, "_http_json", fake):
            result = songid.run_lyrics("some words")
        self.assertEqual(result["match"]["source"], "deezer")
        self.assertEqual(len(fake.calls), 2)
        self.assertIn("api.deezer.com/search?q=", fake.calls[1])
        self.assertIn("limit=3", fake.calls[1])

    def test_deezer_fallback_without_overlap_is_null_match(self):
        fake = FakeHttp(genius=genius_payload(), deezer={"data": [{"title": "I am not a Lyricist", "artist": {"name": "Baby Keem"}}]})
        with patch.object(songid, "_http_json", fake):
            result = songid.run_lyrics("zzzz qqqq not a lyric")
        self.assertEqual(result, {"ok": True, "match": None})

    def test_nothing_matches_gives_null_match(self):
        fake = FakeHttp(genius=genius_payload(), deezer={"data": []})
        with patch.object(songid, "_http_json", fake):
            result = songid.run_lyrics("zzzz qqqq")
        self.assertEqual(result, {"ok": True, "match": None})

    def test_both_lookups_failing_is_an_error(self):
        fake = FakeHttp(genius=OSError("down"), deezer=OSError("down"))
        with patch.object(songid, "_http_json", fake):
            result = songid.run_lyrics("some words")
        self.assertEqual(result, {"ok": False, "error": "lyrics lookup failed"})

    def test_query_normalised_and_urlencoded(self):
        fake = FakeHttp(genius=genius_payload(), deezer={"data": []})
        with patch.object(songid, "_http_json", fake):
            songid.run_lyrics('  "at   first I was\u00a0afraid"  ')
        self.assertIn("q=at%20first%20I%20was%20afraid", fake.calls[0])


class CliTest(unittest.TestCase):
    def run_cli(self, argv, stdin_text=""):
        buf = io.StringIO()
        with patch.object(sys, "stdin", io.StringIO(stdin_text)):
            with redirect_stdout(buf):
                code = songid.main(argv)
        lines = [l for l in buf.getvalue().splitlines() if l.strip()]
        return code, json.loads(lines[-1])

    def test_both_flags_rejected(self):
        code, result = self.run_cli(["--audio", "a.wav", "--lyrics", "words", "--json"])
        self.assertEqual(code, 1)
        self.assertEqual(result["ok"], False)

    def test_neither_flag_rejected(self):
        code, result = self.run_cli(["--json"])
        self.assertEqual(code, 1)
        self.assertEqual(result["ok"], False)

    def test_error_words_are_fixed(self):
        _, result = self.run_cli([])
        self.assertNotIn("a.wav", json.dumps(result))
        self.assertNotIn("http", json.dumps(result))

    def test_lyrics_flag_still_works(self):
        fake = FakeHttp(genius=genius_payload(genius_hit("lyric", 6, EXAMPLE_RESULT)), deezer=RuntimeError("must not be called"))
        with patch.object(songid, "_http_json", fake):
            code, result = self.run_cli(["--lyrics", "at first I was afraid", "--json"])
        self.assertEqual(code, 0)
        self.assertEqual(result["ok"], True)
        self.assertEqual(result["match"]["title"], "Example Song")

    def test_lyrics_stdin_reads_the_words_from_stdin(self):
        fake = FakeHttp(genius=genius_payload(genius_hit("lyric", 6, EXAMPLE_RESULT)), deezer=RuntimeError("must not be called"))
        with patch.object(songid, "_http_json", fake):
            code, result = self.run_cli(["--lyrics-stdin", "--json"], stdin_text="at first I was afraid, I was petrified")
        self.assertEqual(code, 0)
        self.assertEqual(result["ok"], True)
        self.assertEqual(result["match"]["title"], "Example Song")
        self.assertEqual(result["match"]["source"], "genius")

    def test_lyrics_stdin_combined_with_lyrics_or_audio_is_bad_arguments(self):
        for argv in (["--lyrics-stdin", "--lyrics", "words", "--json"], ["--lyrics-stdin", "--audio", "a.wav", "--json"]):
            code, result = self.run_cli(argv, stdin_text="words")
            self.assertEqual(code, 1)
            self.assertEqual(result, {"ok": False, "error": "bad arguments"})

    def test_lyrics_stdin_with_empty_stdin_is_bad_arguments(self):
        for stdin_text in ("", "   \n  "):
            code, result = self.run_cli(["--lyrics-stdin", "--json"], stdin_text=stdin_text)
            self.assertEqual(code, 1)
            self.assertEqual(result, {"ok": False, "error": "bad arguments"})


if __name__ == "__main__":
    unittest.main()
