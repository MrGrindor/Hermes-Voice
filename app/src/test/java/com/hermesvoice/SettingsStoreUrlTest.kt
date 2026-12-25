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
    fun derivesWebSocketBaseUrlAndEnforcesCleartextPolicy() {
        assertEquals(
            "ws://192.168.1.50:30629",
            ServerUrl.toWebSocketBaseUrl("http://192.168.1.50:30629/"),
        )
        assertEquals(
            "wss://192.168.1.50:30629",
            ServerUrl.toWebSocketBaseUrl("https://192.168.1.50:30629/"),
        )
        assertEquals(
            "wss://your-machine.tailnet.ts.net",
            ServerUrl.toWebSocketBaseUrl("https://your-machine.tailnet.ts.net/"),
        )
        assertEquals(
            "wss://example.com/hermes",
            ServerUrl.toWebSocketBaseUrl("https://example.com/hermes/"),
        )

        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.toWebSocketBaseUrl("http://example.com")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.toWebSocketBaseUrl("http://foo.ts.net:30629")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.toWebSocketBaseUrl("http://hermes.local:30629")
        }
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
    fun requireSecureUrlAllowsHttpsAndPrivateHttpOnly() {
        // https public and private hosts are accepted
        assertEquals(
            "https://example.com",
            ServerUrl.requireSecureUrl("https://example.com/"),
        )
        assertEquals(
            "https://foo.ts.net",
            ServerUrl.requireSecureUrl("https://foo.ts.net"),
        )
        assertEquals(
            "https://192.168.1.50:30629",
            ServerUrl.requireSecureUrl("https://192.168.1.50:30629/"),
        )

        // http private literal IPs and localhost are accepted
        assertEquals(
            "http://localhost:30629",
            ServerUrl.requireSecureUrl("http://localhost:30629/"),
        )
        assertEquals(
            "http://127.0.0.1:30629",
            ServerUrl.requireSecureUrl("http://127.0.0.1:30629"),
        )
        assertEquals(
            "http://10.0.0.5:30629",
            ServerUrl.requireSecureUrl("http://10.0.0.5:30629"),
        )
        assertEquals(
            "http://192.168.1.50:30629",
            ServerUrl.requireSecureUrl("http://192.168.1.50:30629"),
        )
        assertEquals(
            "http://172.16.0.1:30629",
            ServerUrl.requireSecureUrl("http://172.16.0.1:30629"),
        )
        assertEquals(
            "http://172.31.255.254:30629",
            ServerUrl.requireSecureUrl("http://172.31.255.254:30629"),
        )
        assertEquals(
            "http://[::1]:30629",
            ServerUrl.requireSecureUrl("http://[::1]:30629"),
        )
        assertEquals(
            "http://[fc00::1]:30629",
            ServerUrl.requireSecureUrl("http://[fc00::1]:30629"),
        )
        assertEquals(
            "http://[fe80::1]:30629",
            ServerUrl.requireSecureUrl("http://[fe80::1]:30629"),
        )

        // http public hosts and hostnames (.ts.net / .local) are rejected
        val exExample = assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.requireSecureUrl("http://example.com")
        }
        assertEquals(
            "Plain http:// is only allowed for private LAN addresses — use https:// for example.com",
            exExample.message,
        )

        val exTsNet = assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.requireSecureUrl("http://foo.ts.net:30629")
        }
        assertEquals(
            "Plain http:// is only allowed for private LAN addresses — use https:// for foo.ts.net",
            exTsNet.message,
        )

        val exLocal = assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.requireSecureUrl("http://hermes.local:30629")
        }
        assertEquals(
            "Plain http:// is only allowed for private LAN addresses — use https:// for hermes.local",
            exLocal.message,
        )

        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.requireSecureUrl("http://8.8.8.8:30629")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.requireSecureUrl("http://172.15.0.1:30629")
        }
        assertThrows(IllegalArgumentException::class.java) {
            ServerUrl.requireSecureUrl("http://[2001:db8::1]:30629")
        }
    }

    @Test
    fun flagsPublicHttpUrlsAndAllowsPrivateOrHttpsUrls() {
        // https is never flagged
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("https://hermes.example.com"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("https://203.0.113.10:30629"))

        // Private / local literal IP http hosts are not flagged as public
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://localhost:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://127.0.0.1:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://127.1.2.3:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://10.0.0.5:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://192.168.1.50:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://172.16.0.1:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://172.31.255.254:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://[::1]:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://[fc00::1]:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://[fd7a:115c:a1e0::1]:30629"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://[fe80::1]:30629"))

        // Private http helper detects private http URLs
        assertTrue(ServerUrl.isPrivateHttpUrl("http://192.168.1.50:30629"))
        assertTrue(ServerUrl.isPrivateHttpUrl("http://localhost:30629"))
        assertFalse(ServerUrl.isPrivateHttpUrl("https://192.168.1.50:30629"))
        assertFalse(ServerUrl.isPrivateHttpUrl("http://example.com"))

        // Public http hosts (including .local and .ts.net names) ARE flagged
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://hermes.example.com"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://hermes.example.com:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://hermes.local:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://box.tailnet.ts.net:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://172.15.0.1:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://172.32.0.1:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://8.8.8.8:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://evil-ts.net:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://notlocal:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://[2001:db8::1]:30629"))
        assertTrue(ServerUrl.isInsecurePublicHttpUrl("http://[fd::1]:30629"))

        // .local and .ts.net are no longer treated as private hosts
        assertFalse(ServerUrl.isPrivateHost("hermes.local"))
        assertFalse(ServerUrl.isPrivateHost("box.tailnet.ts.net"))

        // Invalid / empty URLs do not trigger warning
        assertFalse(ServerUrl.isInsecurePublicHttpUrl(""))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("http://"))
        assertFalse(ServerUrl.isInsecurePublicHttpUrl("not-a-url"))
    }

    @Test
    fun requireSecureUrlRejectsAnythingButSchemeHostPortAndPath() {
        for (url in listOf(
            "https://user@example.com",
            "https://user:secret@example.com/hermes",
            "http://user@192.168.1.50:30629",
            "https://example.com?x=1",
            "https://example.com/hermes?",
            "https://example.com/#top",
            "https://example.com#",
            "http://010.0.0.1:30629",
            "http://192.168.01.50",
            "https://10.0.0.001",
        )) {
            val e = assertThrows(url, IllegalArgumentException::class.java) { ServerUrl.requireSecureUrl(url) }
            assertFalse(url, "secret" in e.message.orEmpty())
        }
        for (url in listOf(
            "https://example.com:8443/hermes/v1",
            "https://0.example.com",
            "http://10.0.0.1:30629",
            "http://127.0.0.1",
            "http://[fe80::1]:30629/hermes",
        )) {
            assertEquals(url, ServerUrl.requireSecureUrl(url))
        }
    }

    @Test
    fun invalidUrlIsNotRepeatedInTheError() {
        for (url in listOf("https://user:secret@exa mple.com", "https://user:secret@example.com/%zz", "https://")) {
            val e = assertThrows(url, IllegalArgumentException::class.java) { ServerUrl.normalizeBaseUrl(url) }
            assertEquals(url, "Invalid server URL", e.message)
            assertEquals(url, null, e.cause)
        }
    }
}
