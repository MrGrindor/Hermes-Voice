package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesClientHelpersTest {

    @Test
    fun accountLabelCombinesPrimaryAndProvider() {
        assertEquals("a@b.c · github", HermesClient.formatAccountLabel("a@b.c", "github"))
        assertEquals("a@b.c", HermesClient.formatAccountLabel("a@b.c", ""))
        assertEquals("", HermesClient.formatAccountLabel("", "github"))
        assertEquals("", HermesClient.formatAccountLabel(" ", " "))
    }

    @Test
    fun audioExtensionFollowsMimeTypeWithMp3Fallback() {
        assertEquals("mp3", HermesClient.audioExtensionForMime("audio/mpeg"))
        assertEquals("wav", HermesClient.audioExtensionForMime("audio/x-wav"))
        assertEquals("ogg", HermesClient.audioExtensionForMime("audio/opus"))
        assertEquals("webm", HermesClient.audioExtensionForMime("audio/webm"))
        assertEquals("m4a", HermesClient.audioExtensionForMime("audio/mp4"))
        assertEquals("mp3", HermesClient.audioExtensionForMime("application/octet-stream"))
    }

    @Test
    fun onlyStringErrorsOfTheServerAreShown() {
        fun error(body: String, code: Int = 422) = HermesClient.extractError(code, body, "Request failed")
        val fallback = "Request failed (HTTP 422)"
        assertEquals(fallback, error("""{"detail":[{"loc":["body","code"],"msg":"bad","input":"secret"}]}"""))
        assertEquals(fallback, error("""{"detail":{"input":"secret"},"error":{"input":"secret"},"message":["secret"]}"""))
        assertEquals("Rate limited (429)", error("""{"detail":["secret"]}""", code = 429))
        assertEquals("a string further on", "Nope", error("""{"detail":["secret"],"message":"Nope"}"""))
        for (key in listOf("detail", "error", "message")) {
            assertEquals(key, "Not allowed", error("""{"$key":" Not allowed "}"""))
            assertEquals(key, "x".repeat(200), error("""{"$key":"${"x".repeat(500)}"}"""))
        }
    }

    @Test
    fun connectedLabelHidesDefaultAndBlankLabels() {
        assertEquals("Connected as a@b.c · github", formatConnectedLabel(" a@b.c · github "))
        assertEquals("Connected", formatConnectedLabel(HermesClient.DEFAULT_CONNECTION_LABEL))
        assertEquals("Connected", formatConnectedLabel("  "))
    }

    @Test
    fun ticketedWsUrlBuildsEncodedGatewayAndSpeakStreamUrls() {
        assertEquals(
            "wss://example.com/api/ws?ticket=a%2Bb%3Dc",
            HermesClient.ticketedWsUrl("wss://example.com", HermesClient.GATEWAY_WS_PATH, "a+b=c"),
        )
        assertEquals(
            "wss://example.com/api/audio/speak-stream?ticket=tok+1",
            HermesClient.ticketedWsUrl("wss://example.com", HermesClient.SPEAK_STREAM_WS_PATH, "tok 1"),
        )
    }

    @Test
    fun preparedAuthValidationRejectsChangedAuthGenerationOnSameServer() {
        val auth = AuthSnapshot("https://a.example", "access", "refresh", "github", 123L)
        assertTrue(
            HermesClient.isPreparedAuthValid(
                preparedBaseUrl = "https://a.example",
                preparedGeneration = 7L,
                currentAuth = auth,
                currentGeneration = 7L,
            )
        )
        // Sign-out followed by sign-in as another account on the same server bumps the generation.
        assertFalse(
            HermesClient.isPreparedAuthValid(
                preparedBaseUrl = "https://a.example",
                preparedGeneration = 7L,
                currentAuth = auth.copy(accessToken = "other-account-token"),
                currentGeneration = 9L,
            )
        )
        assertFalse(
            HermesClient.isPreparedAuthValid(
                preparedBaseUrl = "https://a.example",
                preparedGeneration = 7L,
                currentAuth = AuthSnapshot(baseUrl = "https://a.example"),
                currentGeneration = 7L,
            )
        )
        assertFalse(
            HermesClient.isPreparedAuthValid(
                preparedBaseUrl = "https://a.example",
                preparedGeneration = 7L,
                currentAuth = auth.copy(baseUrl = "https://b.example"),
                currentGeneration = 7L,
            )
        )
    }
}
