package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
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

    @Test
    fun flagsPublicHttpUrlsAndAllowsPrivateOrHttpsUrls() {
        // https is never flagged
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("https://hermes.example.com"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("https://203.0.113.10:30629"))

        // Private / local http hosts are not flagged
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://localhost:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://127.0.0.1:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://127.1.2.3:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://10.0.0.5:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://192.168.1.50:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://172.16.0.1:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://172.31.255.254:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://hermes.local:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://box.tailnet.ts.net:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://[::1]:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://[fc00::1]:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://[fd7a:115c:a1e0::1]:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://[fe80::1]:30629"))

        // Public http hosts ARE flagged
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://hermes.example.com"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://hermes.example.com:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://172.15.0.1:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://172.32.0.1:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://8.8.8.8:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://evil-ts.net:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://notlocal:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://[2001:db8::1]:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://[fd::1]:30629"))

        // Invalid / empty URLs do not trigger warning
        assertFalse(ServerUrl.isInsecurePublicHttpUrl(""))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("not-a-url"))
    }
}
