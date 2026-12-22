package com.hermesvoice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL

class CallbackServerTest {

    @Test
    fun receivesCallbackAndResponds200Html() = runBlocking {
        val server = CallbackServer()
        val port = server.start()
        try {
            val callbackDeferred = async(Dispatchers.IO) {
                server.awaitCallback(timeoutMs = 5_000L)
            }

            val (status, contentType, body) = withContext(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/callback?code=c1&state=s1")
            }

            val result = callbackDeferred.await()
            assertEquals("c1", result.code)
            assertEquals("s1", result.state)
            assertNull(result.error)
            assertEquals(200, status)
            assertTrue("Expected text/html content type, got $contentType", contentType.contains("text/html"))
            assertTrue("Expected HTML body, got $body", body.contains("<html>") || body.contains("<!doctype html>"))
        } finally {
            server.close()
        }
    }

    @Test
    fun ignoresFavicon404AndReturnsSubsequentValidCallback() = runBlocking {
        val server = CallbackServer()
        val port = server.start()
        try {
            val callbackDeferred = async(Dispatchers.IO) {
                server.awaitCallback(timeoutMs = 5_000L)
            }

            val (faviconStatus, _, _) = withContext(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/favicon.ico")
            }
            assertEquals(404, faviconStatus)

            val (callbackStatus, _, body) = withContext(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/callback?code=c2&state=s2")
            }
            assertEquals(200, callbackStatus)
            assertTrue(body.contains("Signed in"))

            val result = callbackDeferred.await()
            assertEquals("c2", result.code)
            assertEquals("s2", result.state)
        } finally {
            server.close()
        }
    }

    @Test
    fun idleSpeculativeConnectionDoesNotBlockValidCallback() = runBlocking {
        val server = CallbackServer()
        val port = server.start()
        var idleSocket: Socket? = null
        try {
            val callbackDeferred = async(Dispatchers.IO) {
                server.awaitCallback(timeoutMs = 5_000L)
            }

            // Open a speculative/preconnect socket that sends nothing and stays open.
            idleSocket = withContext(Dispatchers.IO) {
                Socket("127.0.0.1", port)
            }
            // Give the server a moment to accept socket 1 before opening socket 2.
            delay(50L)

            val startNs = System.nanoTime()
            val (status, _, body) = withContext(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/callback?code=c2&state=s2")
            }
            val result = callbackDeferred.await()
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertEquals(200, status)
            assertTrue("Expected updated HTML copy, got $body", body.contains("Hermes Voice will finish connecting automatically"))
            assertEquals("c2", result.code)
            assertEquals("s2", result.state)
            assertNull(result.error)
            assertTrue("Speculative connection blocked callback: elapsed=${elapsedMs}ms", elapsedMs < 3_000L)
        } finally {
            try {
                idleSocket?.close()
            } catch (_: Exception) {
            }
            server.close()
        }
    }

    @Test
    fun throwsAuthTimeoutExceptionWhenNoCallbackArrives() = runBlocking {
        val server = CallbackServer()
        server.start()
        var timedOut = false
        try {
            server.awaitCallback(timeoutMs = 150L)
        } catch (_: AuthTimeoutException) {
            timedOut = true
        } finally {
            server.close()
        }
        assertTrue("Expected AuthTimeoutException", timedOut)
    }

    private fun httpGet(url: String): Triple<Int, String, String> {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 2_000
        conn.readTimeout = 2_000
        conn.requestMethod = "GET"
        return try {
            val status = conn.responseCode
            val contentType = conn.contentType ?: ""
            val stream = if (status in 200..399) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            Triple(status, contentType, body)
        } finally {
            conn.disconnect()
        }
    }
}
