package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SongIdParsingTest {

    @Test
    fun fullMatchIsParsed() {
        val result = parseSongIdBody(
            """{"ok":true,"match":{"title":"Example Song","artist":"Example Artist","album":"Example Album","year":"1978","source":"shazam"}}""",
        )
        val match = result as SongIdResult.Match
        assertEquals("Example Song", match.title)
        assertEquals("Example Artist", match.artist)
        assertEquals("Example Album", match.album)
        assertEquals("1978", match.year)
        assertEquals("shazam", match.source)
    }

    @Test
    fun missingAlbumYearAndSourceAreDefaults() {
        val result = parseSongIdBody(
            """{"ok":true,"match":{"title":"Song","artist":"Artist"}}""",
        ) as SongIdResult.Match
        assertEquals("Song", result.title)
        assertEquals("Artist", result.artist)
        assertNull(result.album)
        assertNull(result.year)
        assertEquals("", result.source)
    }

    @Test
    fun jsonNullAndEmptyAlbumYearBecomeNull() {
        val result = parseSongIdBody(
            """{"ok":true,"match":{"title":"T","artist":"A","album":null,"year":"","source":"genius"}}""",
        ) as SongIdResult.Match
        assertNull(result.album)
        assertNull(result.year)
        assertEquals("genius", result.source)
    }

    @Test
    fun nullMatchIsNoMatch() {
        assertTrue(parseSongIdBody("""{"ok":true,"match":null}""") is SongIdResult.NoMatch)
        // A non-object match is not a hit either.
        assertTrue(parseSongIdBody("""{"ok":true,"match":"yes"}""") is SongIdResult.NoMatch)
    }

    @Test
    fun nonStringFieldsAreIgnoredSafely() {
        val result = parseSongIdBody(
            """{"ok":true,"match":{"title":42,"artist":null,"album":["x"],"year":{"y":1},"source":true}}""",
        ) as SongIdResult.Match
        assertEquals("", result.title)
        assertEquals("", result.artist)
        assertNull(result.album)
        assertNull(result.year)
        assertEquals("", result.source)
    }

    @Test
    fun stringsAreTrimmedAndCappedAt200Chars() {
        val long = "x".repeat(500)
        val result = parseSongIdBody(
            """{"ok":true,"match":{"title":"  $long  ","artist":" $long ","album":"$long","year":"$long","source":"$long"}}""",
        ) as SongIdResult.Match
        assertEquals("x".repeat(200), result.title)
        assertEquals("x".repeat(200), result.artist)
        assertEquals("x".repeat(200), result.album)
        assertEquals("x".repeat(200), result.year)
        assertEquals("x".repeat(200), result.source)

        val trimmed = parseSongIdBody(
            """{"ok":true,"match":{"title":"  Padded  ","artist":"Artist"}}""",
        ) as SongIdResult.Match
        assertEquals("Padded", trimmed.title)
    }

    @Test
    fun garbageAndMissingMatchKeyThrow() {
        for (body in listOf("", "not json", "[]", """{"ok":true}""", """{"ok":false,"error":"recognition failed"}""")) {
            try {
                parseSongIdBody(body)
                fail("expected HermesException for: $body")
            } catch (e: HermesException) {
                assertEquals("Invalid song recognition response", e.message)
            }
        }
    }
}
