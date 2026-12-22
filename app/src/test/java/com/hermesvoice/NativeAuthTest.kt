package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.net.URLDecoder

class NativeAuthTest {

    @Test
    fun buildRedirectUriUsesLoopbackIpLiteralAndPort() {
        assertEquals("http://127.0.0.1:43210/callback", NativeAuthUrls.buildRedirectUri(43210))
    }

    @Test
    fun buildAuthorizeUrlContainsExpectedQueryParamsAndNoProvider() {
        val redirectUri = NativeAuthUrls.buildRedirectUri(54321)
        val challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        val state = "0123456789abcdef0123456789abcdef"

        val url = NativeAuthUrls.buildAuthorizeUrl(
            baseUrl = "https://box.tailnet.ts.net/",
            redirectUri = redirectUri,
            codeChallenge = challenge,
            state = state,
        )

        assertTrue(url.startsWith("https://box.tailnet.ts.net/auth/native/authorize?"))
        assertFalse("Authorize URL must not contain provider param", url.contains("provider="))

        val uri = URI(url)
        assertEquals("/auth/native/authorize", uri.path)
        val rawQuery = uri.rawQuery
        assertTrue(rawQuery.contains("redirect_uri=http%3A%2F%2F127.0.0.1%3A54321%2Fcallback"))

        val params = rawQuery.split('&').associate { pair ->
            val idx = pair.indexOf('=')
            val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
            val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
            k to v
        }
        assertEquals(challenge, params["code_challenge"])
        assertEquals("S256", params["code_challenge_method"])
        assertEquals(redirectUri, params["redirect_uri"])
        assertEquals(state, params["state"])
        assertFalse(params.containsKey("provider"))
    }
}
