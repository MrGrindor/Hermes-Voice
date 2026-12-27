package com.hermesvoice

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MediaControlTest {

    @Test
    fun parseAcceptsAllSixActionsInAnyCaseAndWhitespace() {
        val expected = listOf(
            "play" to MediaControl.Command.PLAY,
            "pause" to MediaControl.Command.PAUSE,
            "toggle" to MediaControl.Command.TOGGLE,
            "next" to MediaControl.Command.NEXT,
            "previous" to MediaControl.Command.PREVIOUS,
            "stop" to MediaControl.Command.STOP,
        )
        for ((raw, command) in expected) {
            assertEquals(command, MediaControl.parse(raw))
            assertEquals(command, MediaControl.parse(raw.uppercase()))
            assertEquals(command, MediaControl.parse(raw.replaceFirstChar { it.uppercaseChar() }))
            assertEquals(command, MediaControl.parse("  $raw  "))
            assertEquals(command, MediaControl.parse("  ${raw.uppercase()} "))
        }
    }

    @Test
    fun parseRejectsNullBlankAndUnknownValues() {
        assertNull(MediaControl.parse(null))
        assertNull(MediaControl.parse(""))
        assertNull(MediaControl.parse("   "))
        assertNull(MediaControl.parse("louder"))
        assertNull(MediaControl.parse("play next"))
        assertNull(MediaControl.parse("playlist"))
    }

    @Test
    fun keyCodeMapsEveryCommandToItsMediaKeyConstant() {
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY, MediaControl.keyCode(MediaControl.Command.PLAY))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PAUSE, MediaControl.keyCode(MediaControl.Command.PAUSE))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, MediaControl.keyCode(MediaControl.Command.TOGGLE))
        assertEquals(KeyEvent.KEYCODE_MEDIA_NEXT, MediaControl.keyCode(MediaControl.Command.NEXT))
        assertEquals(KeyEvent.KEYCODE_MEDIA_PREVIOUS, MediaControl.keyCode(MediaControl.Command.PREVIOUS))
        assertEquals(KeyEvent.KEYCODE_MEDIA_STOP, MediaControl.keyCode(MediaControl.Command.STOP))
    }

    @Test
    fun labelReturnsTheResultChips() {
        assertEquals("Playing", MediaControl.label(MediaControl.Command.PLAY))
        assertEquals("Paused", MediaControl.label(MediaControl.Command.PAUSE))
        assertEquals("Play/pause", MediaControl.label(MediaControl.Command.TOGGLE))
        assertEquals("Next track", MediaControl.label(MediaControl.Command.NEXT))
        assertEquals("Previous track", MediaControl.label(MediaControl.Command.PREVIOUS))
        assertEquals("Stopped", MediaControl.label(MediaControl.Command.STOP))
    }
}
