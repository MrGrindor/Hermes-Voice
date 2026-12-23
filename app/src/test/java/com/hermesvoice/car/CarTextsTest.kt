package com.hermesvoice.car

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
}
