package com.hermesvoice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongIdIntentTest {

    private val positives = listOf(
        "what song is this",
        "What song is this?",
        "WHAT SONG IS THIS!!!",
        "what's this song",
        "what’s this song?",
        "what is this song",
        "what song is playing",
        "what song is that",
        "what's that song",
        "what's playing",
        "what is playing",
        "name this song",
        "identify this song",
        "identify the song",
        "shazam this",
        "recognize this song",
        "what song is this playing",
        // Trailing filler is stripped.
        "what song is this playing right now",
        "what song is this right now",
        "what song is this please",
        "what's playing right now please",
        "what song is this playing please",
        // Wake-word prefixes are stripped.
        "hey hermes what song is this",
        "Hey Hermes, what's playing?",
        "hermes identify this song",
        "ok hermes name this song please",
        "hey hermes what song is this playing right now",
    )

    private val negatives = listOf(
        "what song was number one in 1990",
        "play a song",
        "what song should i play",
        "what's this song about",
        "what song is this by",
        "what song is playing at the party tonight",
        "hey hermes play a song",
        "what song",
        "shazam",
        "identify",
        "what song is this song",
        "please",
        "hermes",
        "",
        "   ",
        "play that song again",
        "what song is playing in the movie",
    )

    @Test
    fun songRequestPhrasesAreRecognised() {
        for (phrase in positives) {
            assertTrue("expected a song request: \"$phrase\"", SongIdIntent.isSongRequest(phrase))
        }
    }

    @Test
    fun otherQuestionsAreNotSongRequests() {
        for (phrase in negatives) {
            assertFalse("expected no song request: \"$phrase\"", SongIdIntent.isSongRequest(phrase))
        }
    }

    @Test
    fun punctuationCaseAndWhitespaceAreIgnored() {
        assertTrue(SongIdIntent.isSongRequest("  What\tSong   IS  this?  "))
        assertTrue(SongIdIntent.isSongRequest("WHAT'S... PLAYING?!"))
        assertTrue(SongIdIntent.isSongRequest("Hey — Hermes: Shazam this, please."))
        assertFalse(SongIdIntent.isSongRequest("What song was number one in 1990?"))
    }
}
