package com.hermesvoice

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

class TurnGuardTest {
    private val settings = SettingsStore(FakePreferences())
    private val request = Request.Builder().url("http://localhost/api/ws").build()

    @Before
    fun signIn() {
        settings.changeServer("https://a.example")
        settings.saveTokens(AuthSnapshot("https://a.example", "access", "refresh", "github", 123L)) { true }
    }

    /** Runs a real turn against a gateway that calls [duringTurn] before it replies. */
    private fun dropAfterTurn(duringTurn: () -> Unit): TurnDrop? {
        val gateway = FakeGateway { method, req ->
            when (method) {
                "session.resume" -> result(req, """{"session_id":"tip"}""")
                "prompt.submit" -> {
                    duringTurn()
                    result(req, """{"status":"streaming"}""")
                    event("message.complete", """{"text":"ok"}""", session = "")
                }
                else -> return@FakeGateway false
            }
            true
        }
        val guard = TurnGuard(settings)
        val reply = runBlocking {
            withTimeout(20_000L) {
                GatewayTurnRunner(gateway, settings).run(request, "hi", {}, {}, onSessionSaved = guard::onSessionSaved)
            }
        }
        assertEquals("ok", reply)
        return guard.check()
    }

    @Test
    fun theTurnsOwnSessionChangesDoNotDropItsReply() {
        assertNull("first turn creates a session", dropAfterTurn {})
        assertEquals("s1", settings.sessionId)
        assertNull("resume is redirected", dropAfterTurn {})
        assertEquals("tip", settings.sessionId)
        assertNull("nothing changes", dropAfterTurn {})
    }

    @Test
    fun newConversationDropsTheReply() {
        assertEquals(TurnDrop.NewConversation, dropAfterTurn { settings.clearSession() })
        assertEquals("", settings.sessionId)
    }

    @Test
    fun signingOutOrChangingTheServerDropsTheReply() {
        assertEquals(TurnDrop.SignedOut, dropAfterTurn { settings.clearAuth() })
        assertEquals(TurnDrop.SignedOut, dropAfterTurn { settings.changeServer("https://b.example") })
    }

    @Test
    fun aTokenRefreshDoesNotDropTheReply() {
        assertNull(dropAfterTurn { settings.saveTokens(settings.auth().copy(accessToken = "new")) { true } })
    }
}
