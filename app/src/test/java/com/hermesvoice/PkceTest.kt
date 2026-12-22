package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PkceTest {

    @Test
    fun challengeMatchesRfc7636AppendixBVector() {
        val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
        val expectedChallenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM"
        assertEquals(expectedChallenge, Pkce.challengeS256(verifier))
    }

    @Test
    fun newVerifierHasValidLengthAndCharsetAndIsRandom() {
        val v1 = Pkce.newVerifier()
        val v2 = Pkce.newVerifier()

        assertTrue("Verifier length should be 43..128, got ${v1.length}", v1.length in 43..128)
        assertEquals(54, v1.length)
        assertTrue(
            "Verifier must match RFC 7636 unreserved chars",
            v1.matches(Regex("^[A-Za-z0-9\\-._~]+$")),
        )
        assertFalse(v1.contains('='))
        assertNotEquals(v1, v2)
    }

    @Test
    fun challengeIs43CharUnpaddedBase64Url() {
        val verifier = Pkce.newVerifier()
        val challenge = Pkce.challengeS256(verifier)

        assertEquals(43, challenge.length)
        assertTrue(challenge.matches(Regex("^[A-Za-z0-9\\-_]+$")))
        assertFalse(challenge.contains('='))
    }

    @Test
    fun newStateIs32HexCharsAndRandom() {
        val s1 = Pkce.newState()
        val s2 = Pkce.newState()

        assertEquals(32, s1.length)
        assertTrue(s1.matches(Regex("^[0-9a-f]{32}$")))
        assertNotEquals(s1, s2)
    }
}
