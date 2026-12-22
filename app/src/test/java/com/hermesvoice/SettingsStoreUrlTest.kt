package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SettingsStoreUrlTest {

    @Test
    fun normalizesHttpAndHttpsUrlsWithoutAppendingPort() {
        assertEquals(
            "https://your-machine.tailnet.ts.net",
            ServerUrl.normalizeBaseUrl("  https://your-machine.tailnet.ts.net///  "),
        )
        assertEquals(
            "http://192.168.1.50:30629",
            ServerUrl.normalizeBaseUrl("http://192.168.1.50:30629/"),
        )
        assertEquals(
            "https://example.com/hermes",
            ServerUrl.normalizeBaseUrl("HTTPS://example.com/hermes/"),
        )
    }

    @Test
    fun derivesWebSocketBaseUrl() {
        assertEquals(
            "ws://192.168.1.50:30629",
            ServerUrl.toWebSocketBaseUrl("http://192.168.1.50:30629/"),
        )
        assertEquals(
            "wss://your-machine.tailnet.ts.net",
            ServerUrl.toWebSocketBaseUrl("https://your-machine.tailnet.ts.net/"),
        )
    }

    @Test
    fun rejectsEmptyOrInvalidUrls() {
        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.normalizeBaseUrl("")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.normalizeBaseUrl("   ")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.normalizeBaseUrl("192.168.1.50:30629")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.normalizeBaseUrl("ftp://example.com")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.normalizeBaseUrl("https://")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.normalizeBaseUrl("https://my host.local")
        }
    }
}
