package com.hermesvoice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsStoreInterruptTest {
    private val prefs = FakePreferences()

    @Test
    fun interruptByTalkingIsOffByDefault() {
        assertFalse(SettingsStore(prefs).interruptByTalking)
    }

    @Test
    fun interruptByTalkingIsSaved() {
        SettingsStore(prefs).interruptByTalking = true
        assertTrue(SettingsStore(prefs).interruptByTalking)
        SettingsStore(prefs).interruptByTalking = false
        assertFalse(SettingsStore(prefs).interruptByTalking)
    }
}
