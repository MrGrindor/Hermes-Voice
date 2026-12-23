package com.hermesvoice

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamedTextTest {

    @Test
    fun fastTokensAreShownAtTheBoundedRateAndCompletely() = runTest {
        val text = StreamedText(showIntervalMs = 50L)
        val shown = mutableListOf<Pair<Long, String>>()
        val job = launch { text.showWhileStreaming { shown.add(currentTime to it) } }
        repeat(1000) { // 1 s of tokens, one per ms
            text.append("x")
            delay(1L)
        }
        delay(100L) // the last tokens arrive without any further append
        job.cancel()
        assertTrue("${shown.size} updates", shown.size in 15..22)
        shown.zipWithNext { a, b -> assertTrue(b.first - a.first >= 50L) }
        assertEquals("x".repeat(1000), shown.last().second)
        assertEquals("x".repeat(1000), text.toString())
    }

    @Test
    fun aSingleTokenIsShownAtOnce() = runTest {
        val text = StreamedText()
        val shown = mutableListOf<Pair<Long, String>>()
        val job = launch { text.showWhileStreaming { shown.add(currentTime to it) } }
        delay(10L)
        text.append("Hi")
        delay(500L)
        job.cancel()
        assertEquals(listOf(10L to "Hi"), shown)
    }

    @Test
    fun showNewOnlyShowsWhatWasHeldBack() {
        val text = StreamedText()
        val shown = mutableListOf<String>()
        text.append("")
        text.showNew { shown.add(it) }
        text.append("a")
        text.append("b")
        text.showNew { shown.add(it) }
        text.showNew { shown.add(it) }
        assertEquals(listOf("ab"), shown)
    }
}
