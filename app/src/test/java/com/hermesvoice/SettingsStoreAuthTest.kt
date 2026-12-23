package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsStoreAuthTest {
    private val prefs = FakePreferences()
    private val settings = SettingsStore(prefs)
    private val tokens = AuthSnapshot("https://a.example", "access", "refresh", "github", 123L)

    private fun signIn() {
        settings.changeServer("https://a.example/")
        settings.saveTokens(tokens) { true }
        settings.saveAccountLabel("me") { true }
        settings.sessionId = "s1"
    }

    @Test
    fun tokensAreSavedInOneEdit() {
        settings.changeServer("https://a.example")
        val before = prefs.commits
        assertTrue(settings.saveTokens(tokens) { true })
        assertEquals(before + 1, prefs.commits)
        assertEquals(tokens, settings.auth())
        assertTrue(settings.isConfigured)
    }

    @Test
    fun rejectedGuardsLeaveEverythingUntouched() {
        signIn()
        val before = prefs.commits
        assertFalse(settings.saveTokens(tokens.copy(accessToken = "other")) { it.accessToken == "nope" })
        assertFalse(settings.clearAuth { false })
        assertFalse(settings.saveAccountLabel("other") { false })
        assertEquals(before, prefs.commits)
        assertEquals(tokens, settings.auth())
        assertEquals("me", settings.accountLabel)
    }

    @Test
    fun signingOutClearsTokensLabelAndSessionInOneEdit() {
        signIn()
        val before = prefs.commits
        settings.clearAuth()
        assertEquals(before + 1, prefs.commits)
        assertEquals(AuthSnapshot(baseUrl = "https://a.example"), settings.auth())
        assertEquals("", settings.accountLabel)
        assertEquals("", settings.sessionId)
        assertFalse(settings.hasAuth)
    }

    @Test
    fun onlyADifferentServerSignsOut() {
        signIn()
        settings.changeServer("https://a.example/")
        assertEquals(tokens, settings.auth())

        val before = prefs.commits
        settings.changeServer("https://b.example")
        assertEquals(before + 1, prefs.commits)
        assertEquals(AuthSnapshot(baseUrl = "https://b.example"), settings.auth())
    }

    @Test
    fun snapshotsDoNotPrintTokens() {
        assertFalse("access" in tokens.toString() || "refresh" in tokens.toString())
    }
}
