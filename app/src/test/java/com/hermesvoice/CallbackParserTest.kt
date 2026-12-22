package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class CallbackParserTest {

    @Test
    fun parsesCodeAndStateFromHttp11Request() {
        val result = CallbackParser.parse("GET /callback?code=abc&state=xyz HTTP/1.1")
        assertNotNull(result)
        assertEquals("abc", result!!.code)
        assertEquals("xyz", result.state)
        assertNull(result.error)
        assertNull(result.errorDescription)
    }

    @Test
    fun parsesErrorAndErrorDescription() {
        val result = CallbackParser.parse(
            "GET /callback?error=access_denied&error_description=Denied+by+user HTTP/1.1"
        )
        assertNotNull(result)
        assertNull(result!!.code)
        assertNull(result.state)
        assertEquals("access_denied", result.error)
        assertEquals("Denied by user", result.errorDescription)
    }

    @Test
    fun rejectsNonCallbackPathsAndNonGetMethods() {
        assertNull(CallbackParser.parse("GET / HTTP/1.1"))
        assertNull(CallbackParser.parse("GET /favicon.ico HTTP/1.1"))
        assertNull(CallbackParser.parse("GET /callback/extra?code=abc&state=xyz HTTP/1.1"))
        assertNull(CallbackParser.parse("POST /callback?code=abc&state=xyz HTTP/1.1"))
        assertNull(CallbackParser.parse("HEAD /callback?code=abc&state=xyz HTTP/1.1"))
        assertNull(CallbackParser.parse(""))
    }

    @Test
    fun decodesUrlEncodedValuesAndIgnoresExtraParams() {
        val result = CallbackParser.parse(
            "GET /callback?foo=bar&code=a%2Fb%2Bc%3D1&state=st%201&extra=ignored HTTP/1.1"
        )
        assertNotNull(result)
        assertEquals("a/b+c=1", result!!.code)
        assertEquals("st 1", result.state)
        assertNull(result.error)
        assertNull(result.errorDescription)
    }

    @Test
    fun acceptsHttp10AndTrailingWhitespace() {
        val result = CallbackParser.parse("GET /callback?code=c1&state=s1 HTTP/1.0\r\n  ")
        assertNotNull(result)
        assertEquals("c1", result!!.code)
        assertEquals("s1", result.state)
    }
}
