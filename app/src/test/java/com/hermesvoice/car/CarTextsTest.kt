package com.hermesvoice.car

import com.hermesvoice.ActionResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarTextsTest {

    @Test
    fun shortTextUnchanged() {
        assertEquals("Hello Hermes", CarTexts.fit("Hello Hermes", 80))
        assertEquals("exact", CarTexts.fit("exact", 5))
    }

    @Test
    fun collapsesWhitespaceAndTrims() {
        assertEquals("hello world", CarTexts.fit("hello\nworld", 80))
        assertEquals("a b c d", CarTexts.fit("  a\t\tb\r\n\n c   d  ", 80))
    }

    @Test
    fun truncatesWithEllipsisWithinMaxBound() {
        val input = "The quick brown fox jumps over the lazy dog"
        val fitted = CarTexts.fit(input, 20)
        assertTrue("Expected length <= 20, got ${fitted.length}: '$fitted'", fitted.length <= 20)
        assertTrue("Expected trailing ellipsis: '$fitted'", fitted.endsWith("…"))
        assertEquals("The quick brown fox…", fitted)
    }

    @Test
    fun trimsTrailingSpaceBeforeEllipsis() {
        val fitted = CarTexts.fit("hello world", 7)
        assertEquals("hello…", fitted)
        assertTrue(fitted.length <= 7)
    }

    @Test
    fun maxZeroOrNegativeReturnsEmpty() {
        assertEquals("", CarTexts.fit("hello", 0))
        assertEquals("", CarTexts.fit("hello", -5))
        assertEquals("", CarTexts.fit("", 0))
    }

    @Test
    fun maxOneReturnsEllipsisForNonEmpty() {
        assertEquals("…", CarTexts.fit("hello", 1))
        assertEquals("a", CarTexts.fit("a", 1))
    }

    @Test
    fun surrogatePairSafetyForEmoji() {
        // Each emoji is 2 UTF-16 code units (surrogate pair).
        val emojis = "😀😀😀😀😀" // 10 UTF-16 chars
        for (max in 1..12) {
            val fitted = CarTexts.fit(emojis, max)
            assertTrue("Length ${fitted.length} exceeded max=$max", fitted.length <= max)
            for (i in fitted.indices) {
                val c = fitted[i]
                if (Character.isHighSurrogate(c)) {
                    assertTrue(
                        "Unpaired high surrogate at index $i for max=$max",
                        i + 1 < fitted.length && Character.isLowSurrogate(fitted[i + 1]),
                    )
                } else if (Character.isLowSurrogate(c)) {
                    assertTrue(
                        "Unpaired low surrogate at index $i for max=$max",
                        i > 0 && Character.isHighSurrogate(fitted[i - 1]),
                    )
                }
            }
        }
        assertEquals("😀😀…", CarTexts.fit(emojis, 5))
        assertEquals("😀…", CarTexts.fit(emojis, 4))
        assertEquals("…", CarTexts.fit(emojis, 2))
        assertEquals(emojis, CarTexts.fit(emojis, 10))
        assertFalse(CarTexts.fit(emojis, 10).endsWith("…"))
    }

    @Test
    fun emptyAndWhitespaceOnlyInput() {
        assertEquals("", CarTexts.fit("", 80))
        assertEquals("", CarTexts.fit("   \t\n\r  ", 80))
    }

    // ---- lines() ----

    private fun assertNoSplitSurrogates(s: String) {
        for (i in s.indices) {
            val c = s[i]
            if (Character.isHighSurrogate(c)) {
                assertTrue("Unpaired high surrogate at $i in '$s'", i + 1 < s.length && Character.isLowSurrogate(s[i + 1]))
            } else if (Character.isLowSurrogate(c)) {
                assertTrue("Unpaired low surrogate at $i in '$s'", i > 0 && Character.isHighSurrogate(s[i - 1]))
            }
        }
    }

    @Test
    fun linesDefaultsMatchCarScreenRules() {
        assertEquals(78, CarTexts.LINE_MAX)
        assertEquals(2, CarTexts.ROW_LINES_MAX)
    }

    @Test
    fun linesEmptyAndBlankGiveNoLines() {
        assertEquals(emptyList<String>(), CarTexts.lines(""))
        assertEquals(emptyList<String>(), CarTexts.lines(" \n\t "))
    }

    @Test
    fun linesShortTextIsOneCollapsedLine() {
        assertEquals(listOf("hello world"), CarTexts.lines("  hello \n\n world "))
        val exact = "a".repeat(78)
        assertEquals(listOf(exact), CarTexts.lines(exact))
    }

    @Test
    fun linesSplitOnWordBoundary() {
        assertEquals(listOf("one two", "three"), CarTexts.lines("one two three", 9, 2))
        // The word ends exactly at the limit: it stays on the first line.
        assertEquals(listOf("one two12", "three"), CarTexts.lines("one two12 three", 9, 2))
    }

    @Test
    fun linesLastLineIsFittedWithEllipsis() {
        val result = CarTexts.lines("one two three four five six", 9, 2)
        // fit() on the last line is a plain char cut, exactly like the single-line rule.
        assertEquals(listOf("one two", "three fo…"), result)
        result.forEach { assertTrue(it.length <= 9) }
    }

    @Test
    fun linesHardSplitForSingleLongWord() {
        assertEquals(listOf("abcde", "fghij"), CarTexts.lines("abcdefghij", 5, 2))
        assertEquals(listOf("abcde", "fghi…"), CarTexts.lines("abcdefghijk", 5, 2))
    }

    @Test
    fun linesRespectMaxLines() {
        assertEquals(listOf("one two…"), CarTexts.lines("one two three", 9, 1))
        assertEquals(listOf("aa", "bb", "cc"), CarTexts.lines("aa bb cc", 2, 3))
        assertEquals(emptyList<String>(), CarTexts.lines("text", 9, 0))
        assertEquals(emptyList<String>(), CarTexts.lines("text", 0, 2))
    }

    @Test
    fun linesLongReplyFitsTwoRowLines() {
        val reply = (1..60).joinToString(" ") { "word$it" }
        val result = CarTexts.lines(reply)
        assertEquals(2, result.size)
        result.forEach { assertTrue("too long: ${it.length}", it.length <= 78) }
        assertTrue(result[1].endsWith("…"))
        assertFalse(result[0].endsWith(" "))
    }

    @Test
    fun linesSurrogatePairSafe() {
        val emojis = "😀".repeat(10) // 20 UTF-16 units, no spaces
        for (max in 1..21) {
            val result = CarTexts.lines(emojis, max, 2)
            result.forEach {
                assertTrue("len ${it.length} > $max", it.length <= max)
                assertNoSplitSurrogates(it)
            }
        }
        assertEquals(listOf("😀😀", "😀😀…"), CarTexts.lines(emojis, 5, 2))
        assertEquals(listOf("…"), CarTexts.lines(emojis, 1, 2))
    }

    // ---- lastLines() ----

    @Test
    fun lastLinesEqualLinesWhileTheTextFits() {
        assertEquals(emptyList<String>(), CarTexts.lastLines("  "))
        assertEquals(listOf("one two", "three"), CarTexts.lastLines(" one two \n three", 9, 2))
        assertEquals(emptyList<String>(), CarTexts.lastLines("text", 9, 0))
    }

    @Test
    fun lastLinesShowTheEndOfLongText() {
        assertEquals(listOf("three", "four five", "six"), CarTexts.lastLines("one two three four five six", 9, 3))
        assertEquals(listOf("four five", "six"), CarTexts.lastLines("one two three four five six", 9, 2))
        assertEquals(listOf("six"), CarTexts.lastLines("one two three four five six", 9, 1))
    }

    @Test
    fun captionsKeepUpWithALongReply() {
        val reply = (1..200).joinToString(" ") { "word$it" }
        var previous = emptyList<String>()
        for (ms in 1000..60_000 step 250) {
            val spoken = CarTexts.spokenPrefix(reply, ms, 60_000)
            val shown = CarTexts.lastLines(spoken)
            assertTrue(shown.size <= 2 && shown.all { it.length <= 78 && !it.endsWith("…") })
            assertTrue(spoken.endsWith(shown.joinToString(" ")))
            // Either the last line grows or the captions scroll by a line; words do not jump about.
            if (previous.size == 2) assertTrue(shown[0] == previous[0] || shown[0].startsWith(previous[1]))
            previous = shown
        }
        assertTrue(previous.last().endsWith("word200"))
    }

    // ---- spokenPrefix() ----

    @Test
    fun spokenPrefixNothingBeforeStartOrWithoutDuration() {
        assertEquals("", CarTexts.spokenPrefix("hello world", 0, 1000))
        assertEquals("", CarTexts.spokenPrefix("hello world", -5, 1000))
        assertEquals("", CarTexts.spokenPrefix("hello world", 500, 0))
        assertEquals("", CarTexts.spokenPrefix("hello world", 500, -1))
    }

    @Test
    fun spokenPrefixWholeCollapsedTextAtOrAfterEnd() {
        assertEquals("hello world", CarTexts.spokenPrefix(" hello \n world ", 1000, 1000))
        assertEquals("hello world", CarTexts.spokenPrefix("hello world", 1500, 1000))
    }

    @Test
    fun spokenPrefixSnapsBackToWordBoundary() {
        val text = "aaaa bbbb cccc dddd" // 19 chars
        // 19 * 500 / 1000 = 9 -> index 9 is the space after "bbbb": whole words.
        assertEquals("aaaa bbbb", CarTexts.spokenPrefix(text, 500, 1000))
        // 19 * 600 / 1000 = 11 -> inside "cccc": back to "aaaa bbbb".
        assertEquals("aaaa bbbb", CarTexts.spokenPrefix(text, 600, 1000))
        // 19 * 263 / 1000 = 4 -> right at the space after "aaaa".
        assertEquals("aaaa", CarTexts.spokenPrefix(text, 263, 1000))
        // 19 * 300 / 1000 = 5 -> start of "bbbb" (previous char is a space).
        assertEquals("aaaa", CarTexts.spokenPrefix(text, 300, 1000))
        // 19 * 999 / 1000 = 18 -> inside the last word.
        assertEquals("aaaa bbbb cccc", CarTexts.spokenPrefix(text, 999, 1000))
    }

    @Test
    fun spokenPrefixSingleLongWordCutAtComputedLength() {
        assertEquals("abcde", CarTexts.spokenPrefix("abcdefghij", 500, 1000))
        // Inside the first word of a multi-word text there is no earlier boundary either.
        assertEquals("abc", CarTexts.spokenPrefix("abcdefghij klm", 250, 1000))
    }

    @Test
    fun spokenPrefixTinyShareIsEmpty() {
        assertEquals("", CarTexts.spokenPrefix("hello world", 1, 1000))
    }

    @Test
    fun spokenPrefixCollapsesWhitespace() {
        // Collapsed: "aaaa bbbb" (9 chars); 9 * 600 / 1000 = 5 -> start of "bbbb".
        assertEquals("aaaa", CarTexts.spokenPrefix("aaaa \n\n\t  bbbb", 600, 1000))
    }

    @Test
    fun spokenPrefixSurrogatePairSafe() {
        val emojis = "😀".repeat(5) // 10 UTF-16 units
        for (pos in 1..999) {
            val p = CarTexts.spokenPrefix(emojis, pos, 1000)
            assertNoSplitSurrogates(p)
            assertTrue(emojis.startsWith(p))
        }
        // 10 * 150 / 1000 = 1 -> mid-pair, backs off to nothing.
        assertEquals("", CarTexts.spokenPrefix(emojis, 150, 1000))
        // 10 * 350 / 1000 = 3 -> mid-pair, backs off to one emoji.
        assertEquals("😀", CarTexts.spokenPrefix(emojis, 350, 1000))
    }

    @Test
    fun spokenPrefixNoOverflowOnLongDurations() {
        val text = "x".repeat(10_000)
        assertEquals(5_000, CarTexts.spokenPrefix(text, Int.MAX_VALUE / 2, Int.MAX_VALUE - 1).length)
    }

    @Test
    fun onlyActionsThatHappenedGetACheckMark() {
        assertEquals("", CarTexts.actionSummary(emptyList()))
        assertEquals(
            "✓ Timer set · Pasta · 2:00",
            CarTexts.actionSummary(listOf(ActionResult("Timer set · Pasta · 2:00", done = true))),
        )
        assertEquals(
            "✓ Flashlight on · Open the phone and tap the notification to open Spotify",
            CarTexts.actionSummary(
                listOf(
                    ActionResult("Flashlight on", done = true),
                    ActionResult("Open the phone and tap the notification to open Spotify", done = false),
                ),
            ),
        )
    }
}
