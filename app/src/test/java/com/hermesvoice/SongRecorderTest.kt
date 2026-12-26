package com.hermesvoice

import android.media.AudioManager
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SongRecorderTest {
    @Test
    fun callModesEndASongCapture() {
        assertTrue(SongRecorder.isCallMode(AudioManager.MODE_IN_CALL))
        assertTrue(SongRecorder.isCallMode(AudioManager.MODE_IN_COMMUNICATION))
    }

    @Test
    fun normalModesDoNot() {
        assertFalse(SongRecorder.isCallMode(AudioManager.MODE_NORMAL))
        assertFalse(SongRecorder.isCallMode(AudioManager.MODE_RINGTONE))
        assertFalse(SongRecorder.isCallMode(AudioManager.MODE_IN_CALL - 100))
    }
}
