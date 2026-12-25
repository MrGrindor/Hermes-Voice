package com.hermesvoice.car

import com.hermesvoice.HermesClient
import com.hermesvoice.HermesException
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

class CarErrorNoteTest {
    @Test
    fun anExpiredSessionAsksToSignIn() {
        assertEquals(
            "Sign in again on your phone",
            carErrorNote(HermesException(HermesClient.SESSION_EXPIRED_MESSAGE, mayHaveRun = true)),
        )
        assertEquals("Request failed", carErrorNote(IOException(HermesClient.SESSION_EXPIRED_MESSAGE)))
    }

    @Test
    fun aServerThatCannotSwitchAgentsHasAFixedNote() {
        assertEquals(
            "Can't switch agents on this server",
            carErrorNote(HermesException(HermesClient.SWITCH_AGENTS_MESSAGE)),
        )
        assertEquals("Request failed", carErrorNote(IOException(HermesClient.SWITCH_AGENTS_MESSAGE)))
    }

    @Test
    fun onlyTheStatusCodeOfAnHttpErrorIsShown() {
        assertEquals(
            "Request failed (HTTP 502)",
            carErrorNote(HermesException("WebSocket error: HTTP 502: bad gateway at hermes.example.com")),
        )
        assertEquals("Request failed (HTTP 422)", carErrorNote(HermesException("Transcription failed (HTTP 422)")))
        assertEquals("Request failed", carErrorNote(HermesException("HTTP 5021 or HTTP 50")))
    }

    @Test
    fun otherMessagesAreNeverShown() {
        for (e in listOf(
            HermesException("Agent 'work' is not available on this server"),
            HermesException("half of a private answer"),
            IOException("Unable to resolve host hermes.example.com"),
            RuntimeException(),
        )) {
            assertEquals("Request failed", carErrorNote(e))
        }
    }
}
