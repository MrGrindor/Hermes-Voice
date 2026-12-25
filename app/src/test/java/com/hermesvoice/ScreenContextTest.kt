package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenContextTest {

    private fun snapshot(capturedAtRealtimeMs: Long = 1_000L) = ScreenSnapshot(
        packageName = "com.example.app",
        appLabel = "App",
        textLines = listOf("hello"),
        capturedAtRealtimeMs = capturedAtRealtimeMs,
    )

    @Test
    fun blockForPromptNeedsEnabledServiceAndSnapshot() {
        ScreenContext.clear()
        val snap = snapshot()

        // No snapshot yet.
        assertNull(ScreenContext.blockForPrompt(2_000L, enabled = true, serviceActive = true))

        ScreenContext.update(snap)
        assertNull(ScreenContext.blockForPrompt(2_000L, enabled = false, serviceActive = true))
        assertNull(ScreenContext.blockForPrompt(2_000L, enabled = true, serviceActive = false))

        val block = ScreenContext.blockForPrompt(2_000L, enabled = true, serviceActive = true)
        assertTrue(block != null)
        assertTrue(block!!.contains("[Screen context:"))
        assertTrue(block.contains("captured 1s ago"))
    }

    @Test
    fun blockForPromptReturnsNullWhenStaleOrEmpty() {
        ScreenContext.update(snapshot(capturedAtRealtimeMs = 1_000L))
        assertNull(ScreenContext.blockForPrompt(1_000L + ScreenContextFormat.MAX_AGE_MS + 1, true, true))

        ScreenContext.update(
            snapshot().copy(textLines = emptyList())
        )
        assertNull(ScreenContext.blockForPrompt(2_000L, enabled = true, serviceActive = true))
    }

    @Test
    fun clearDropsTheSnapshot() {
        ScreenContext.update(snapshot())
        assertEquals("com.example.app", ScreenContext.current()?.packageName)
        ScreenContext.clear()
        assertNull(ScreenContext.current())
        assertNull(ScreenContext.blockForPrompt(2_000L, enabled = true, serviceActive = true))
    }
}
