package com.hermesvoice

/** What the gateway's `songid` plugin answered for one clip or one lyric query. */
sealed class SongIdResult {
    data class Match(
        val title: String,
        val artist: String,
        val album: String?,
        val year: String?,
        val source: String = "",
    ) : SongIdResult()

    data object NoMatch : SongIdResult()
}

/**
 * Parses the 200 body of `POST /api/plugins/songid/identify`: `match` is an object or JSON null.
 * Strings only via [optStringValue] (never an array/object dump, trimmed, capped at 200 chars);
 * empty album/year become null. Unparsable JSON or a missing `match` key is an invalid response.
 */
internal fun parseSongIdBody(body: String): SongIdResult {
    val json = parseJsonOrNull(body) ?: throw HermesException("Invalid song recognition response")
    if (!json.has("match")) throw HermesException("Invalid song recognition response")
    val match = json.optJSONObject("match") ?: return SongIdResult.NoMatch
    return SongIdResult.Match(
        title = match.optStringValue("title"),
        artist = match.optStringValue("artist"),
        album = match.optStringValue("album").ifEmpty { null },
        year = match.optStringValue("year").ifEmpty { null },
        source = match.optStringValue("source"),
    )
}

/**
 * Matches the spoken "what song is this?" intent on the STT transcript, so the app can answer it
 * directly (record + gateway song ID) without an agent turn. Pure string matching: case and
 * punctuation are ignored, a leading "hey hermes" / "hermes" / "ok hermes" and an optional trailing
 * "please" / "right now" / "playing right now" / "playing" are stripped first.
 */
internal object SongIdIntent {
    /** Normalised (lowercase, no apostrophes/punctuation) phrases that mean "identify the song". */
    private val PHRASES = setOf(
        "what song is this",
        "whats this song",
        "what is this song",
        "what song is playing",
        "what song is that",
        "whats that song",
        "whats playing",
        "what is playing",
        "name this song",
        "identify this song",
        "identify the song",
        "shazam this",
        "recognize this song",
        "what song is this playing",
    )

    private val LEADING = listOf("hey hermes", "ok hermes", "hermes")
    private val TRAILING = listOf("playing right now", "right now", "playing", "please")

    fun isSongRequest(transcript: String): Boolean {
        var text = normalize(transcript)
        var stripped = true
        while (stripped) {
            stripped = false
            for (prefix in LEADING) {
                if (text.length > prefix.length && text.startsWith("$prefix ")) {
                    text = text.removePrefix("$prefix ").trimStart()
                    stripped = true
                }
            }
        }
        return matchesAfterFiller(text)
    }

    /** Tries every trailing-filler combination (a greedy strip can take the wrong one). */
    private fun matchesAfterFiller(text: String): Boolean {
        if (text in PHRASES) return true
        for (suffix in TRAILING) {
            if (text.length > suffix.length && text.endsWith(" $suffix") &&
                matchesAfterFiller(text.removeSuffix(" $suffix").trimEnd())
            ) {
                return true
            }
        }
        return false
    }

    private fun normalize(transcript: String): String {
        val lower = transcript.lowercase().replace('’', '\'')
        val sb = StringBuilder(lower.length)
        var lastWasSpace = true
        for (ch in lower) {
            if (ch == '\'' ) continue
            if (ch.isLetterOrDigit()) {
                sb.append(ch)
                lastWasSpace = false
            } else if (!lastWasSpace) {
                sb.append(' ')
                lastWasSpace = true
            }
        }
        return sb.toString().trimEnd()
    }
}
