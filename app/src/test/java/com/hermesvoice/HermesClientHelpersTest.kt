package com.hermesvoice

import org.junit.Assert.assertEquals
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
    fun connectedLabelHidesDefaultAndBlankLabels() {
        assertEquals("Connected as a@b.c · github", formatConnectedLabel(" a@b.c · github "))
        assertEquals("Connected", formatConnectedLabel(HermesClient.DEFAULT_CONNECTION_LABEL))
        assertEquals("Connected", formatConnectedLabel("  "))
    }
}
