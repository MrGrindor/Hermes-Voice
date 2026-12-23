package com.hermesvoice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpeechFilesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val cacheDir get() = folder.root
    private val audio = TtsAudio(byteArrayOf(1, 2, 3), "mp3")
    private val names get() = cacheDir.list()!!.sorted()

    @Test
    fun aFileThatWasNotPlayedIsDiscarded() {
        val pending = PendingSpeechFile()
        pending.write(cacheDir, PHONE_SPEECH_PREFIX, audio)
        assertEquals(1, names.size)
        pending.discard()
        pending.discard()
        assertTrue(names.isEmpty())
    }

    @Test
    fun aFileHandedToPlaybackIsNoLongerDiscarded() {
        val pending = PendingSpeechFile()
        pending.write(cacheDir, PHONE_SPEECH_PREFIX, audio)
        val taken = pending.take()!!
        pending.discard()
        assertArrayEquals(audio.bytes, taken.readBytes())
        assertEquals("mp3", taken.extension)
        assertNull(pending.take())
    }

    @Test
    fun writingReplacesOnlyFilesOfTheSamePrefix() {
        folder.newFile("tts_1.mp3")
        folder.newFile("cartts_1.mp3")
        folder.newFile("other.txt")
        val pending = PendingSpeechFile()
        pending.write(cacheDir, PHONE_SPEECH_PREFIX, audio)
        val written = pending.take()!!.name
        assertEquals(listOf("cartts_1.mp3", "other.txt", written).sorted(), names)
    }

    @Test
    fun startupCleanupLeavesNewAndForeignFiles() {
        val startMs = 1_000_000_000L
        for (name in listOf("tts_old.mp3", "cartts_old.wav", "other.txt")) {
            folder.newFile(name).setLastModified(startMs - 10_000L)
        }
        folder.newFile("tts_new.mp3").setLastModified(startMs + 10_000L)
        deleteStaleSpeechFiles(cacheDir, beforeMs = startMs)
        assertEquals(listOf("other.txt", "tts_new.mp3"), names)
    }
}
