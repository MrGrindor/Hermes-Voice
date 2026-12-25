package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
    fun aServerChangeOnlyNeedsConfirmingWhenItEndsASignIn() {
        settings.changeServer("https://a.example")
        assertFalse(settings.changingServerSignsOut("https://b.example"))
        signIn()
        assertFalse(settings.changingServerSignsOut(" https://a.example/ "))
        assertTrue(settings.changingServerSignsOut("https://b.example"))
        assertTrue(settings.changingServerSignsOut(""))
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

    @Test
    fun authGenerationBumpsOnSignOutServerChangeAndNewSignInButNotTokenRefresh() {
        signIn()
        val g0 = settings.authGeneration()

        // Token refresh must not bump auth generation.
        assertTrue(settings.saveTokens(tokens.copy(accessToken = "refreshed")) { true })
        assertEquals(g0, settings.authGeneration())

        // Guarded clearAuth that does not match must not bump.
        assertFalse(settings.clearAuth { false })
        assertEquals(g0, settings.authGeneration())

        // Same server does not sign out or bump.
        settings.changeServer("https://a.example/")
        assertEquals(g0, settings.authGeneration())

        // Sign-out bumps.
        settings.clearAuth()
        val g1 = settings.authGeneration()
        assertTrue(g1 > g0)

        // New sign-in bumps (and another SettingsStore instance sees the same generation).
        val otherStore = SettingsStore(prefs)
        settings.noteNewSignIn()
        val g2 = settings.authGeneration()
        assertTrue(g2 > g1)
        assertEquals(g2, otherStore.authGeneration())

        // Switching to a different server bumps.
        settings.changeServer("https://b.example")
        val g3 = settings.authGeneration()
        assertTrue(g3 > g2)
    }

    @Test
    fun compareAndSetSessionOnlyUpdatesWhenStoredValueMatchesExpected() {
        settings.sessionId = "s1"
        assertFalse(settings.compareAndSetSession("other", "s2"))
        assertEquals("s1", settings.sessionId)

        assertTrue(settings.compareAndSetSession("s1", "s2"))
        assertEquals("s2", settings.sessionId)

        settings.clearSession()
        assertFalse(settings.compareAndSetSession("s2", "s3"))
        assertEquals("", settings.sessionId)
    }

    @Test
    fun sessionGenerationBumpsWhenTheConversationChanges() {
        signIn()
        var last = settings.sessionGeneration()
        fun assertBumped(expected: Boolean, what: String) {
            val now = settings.sessionGeneration()
            if (expected) assertNotEquals(what, last, now) else assertEquals(what, last, now)
            last = now
        }

        settings.sessionId
        settings.auth()
        assertBumped(false, "reads")
        assertFalse(settings.compareAndSetSession("other", "s2"))
        assertBumped(false, "failed compare-and-set")
        assertTrue(settings.compareAndSetSession("s1", "s1"))
        assertBumped(false, "compare-and-set to the same id")
        assertTrue(settings.compareAndSetSession("s1", "s2"))
        assertBumped(true, "compare-and-set")
        settings.clearSession()
        assertBumped(true, "clear")
        // A first turn may be about to store its id, so this has to be noticeable too.
        settings.clearSession()
        assertBumped(true, "clear without a stored id")
        assertTrue(settings.saveTokens(tokens.copy(accessToken = "refreshed")) { true })
        assertBumped(false, "token refresh")
        settings.clearAuth()
        assertBumped(true, "sign-out")
        assertEquals(last, SettingsStore(prefs).sessionGeneration())
    }

    @Test
    fun choosingAnotherAgentStartsANewConversationInOneEdit() {
        assertEquals("", settings.agentProfile)
        signIn()
        val commits = prefs.commits
        val generation = settings.sessionGeneration()
        settings.agentProfile = " work "
        assertEquals("work", settings.agentProfile)
        assertEquals("", settings.sessionId)
        assertEquals(commits + 1, prefs.commits)
        assertNotEquals(generation, settings.sessionGeneration())
    }

    @Test
    fun conversationModeIsOffUntilSwitchedOn() {
        assertFalse(settings.continuousConversation)
        settings.continuousConversation = true
        assertTrue(SettingsStore(prefs).continuousConversation)
        assertTrue(prefs.getBoolean("continuous_conversation", false))
    }

    @Test
    fun theWakeWordIsOffUntilSwitchedOn() {
        assertFalse(settings.wakeWordEnabled)
        settings.wakeWordEnabled = true
        assertTrue(SettingsStore(prefs).wakeWordEnabled)
        assertTrue(prefs.getBoolean("wake_word_enabled", false))
    }

    @Test
    fun screenContextIsOffUntilSwitchedOn() {
        assertFalse(settings.screenContext)
        settings.screenContext = true
        assertTrue(SettingsStore(prefs).screenContext)
        assertTrue(prefs.getBoolean("screen_context", false))
    }

    @Test
    fun choosingTheSameAgentKeepsTheConversation() {
        signIn()
        settings.agentProfile = "work"
        settings.sessionId = "s2"
        val generation = settings.sessionGeneration()
        settings.agentProfile = " work "
        assertEquals("s2", settings.sessionId)
        assertEquals(generation, settings.sessionGeneration())
    }

    @Test
    fun theAgentBelongsToTheServerNotToTheSignIn() {
        signIn()
        settings.agentProfile = "work"
        settings.clearAuth()
        assertEquals("work", settings.agentProfile)
        settings.changeServer("https://a.example/")
        assertEquals("work", settings.agentProfile)
        settings.changeServer("https://b.example")
        assertEquals("", settings.agentProfile)
    }
}
