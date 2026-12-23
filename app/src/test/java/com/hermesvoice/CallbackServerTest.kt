package com.hermesvoice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
                server.awaitCallback(timeoutMs = 5_000L, expectedState = "s1")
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
                server.awaitCallback(timeoutMs = 5_000L, expectedState = "s2")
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
                server.awaitCallback(timeoutMs = 5_000L, expectedState = "s2")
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
    fun mismatchedStateIsRejectedAndKeepsWaiting() = runBlocking {
        val server = CallbackServer()
        val port = server.start()
        try {
            val callbackDeferred = async(Dispatchers.IO) {
                server.awaitCallback(timeoutMs = 5_000L, expectedState = "GOOD_STATE")
            }

            val startNs = System.nanoTime()
            val (badStatus, badContentType, badBody) = withContext(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/callback?code=x&state=WRONG")
            }
            assertEquals(400, badStatus)
            assertTrue("Expected text/html, got $badContentType", badContentType.contains("text/html"))
            assertTrue("Expected invalid state copy, got $badBody", badBody.contains("Invalid sign-in state."))
            assertFalse("Server must keep waiting after mismatched state", callbackDeferred.isCompleted)

            val (goodStatus, goodContentType, goodBody) = withContext(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/callback?code=real_code&state=GOOD_STATE")
            }
            val result = callbackDeferred.await()
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            assertEquals(200, goodStatus)
            assertTrue("Expected text/html, got $goodContentType", goodContentType.contains("text/html"))
            assertTrue("Expected HTML body, got $goodBody", goodBody.contains("Signed in"))
            assertEquals("real_code", result.code)
            assertEquals("GOOD_STATE", result.state)
            assertNull(result.error)
            assertTrue("Expected fast completion after valid state: elapsed=${elapsedMs}ms", elapsedMs < 3_000L)
        } finally {
            server.close()
        }
    }

    @Test
    fun errorRequiresMatchingState() = runBlocking {
        val server = CallbackServer()
        val port = server.start()
        try {
            val callbackDeferred = async(Dispatchers.IO) {
                server.awaitCallback(timeoutMs = 5_000L, expectedState = "EXPECTED_STATE")
            }

            val (badStatus, _, badBody) = withContext(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/callback?error=access_denied&error_description=Spoofed&state=WRONG")
            }
            assertEquals(400, badStatus)
            assertTrue("Expected invalid state copy, got $badBody", badBody.contains("Invalid sign-in state."))
            assertFalse("Mismatched-state error must not complete flow", callbackDeferred.isCompleted)

            val (goodStatus, goodContentType, goodBody) = withContext(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/callback?error=access_denied&error_description=Denied&state=EXPECTED_STATE")
            }
            val result = callbackDeferred.await()

            assertEquals(200, goodStatus)
            assertTrue("Expected text/html, got $goodContentType", goodContentType.contains("text/html"))
            assertTrue("Expected error HTML body, got $goodBody", goodBody.contains("Sign-in did not complete"))
            assertEquals("access_denied", result.error)
            assertEquals("Denied", result.errorDescription)
            assertEquals("EXPECTED_STATE", result.state)
        } finally {
            server.close()
        }
    }

    @Test
    fun missingCodeWithMatchingStateIsRejectedAndKeepsWaiting() = runBlocking {
        val server = CallbackServer()
        val port = server.start()
        try {
            val callbackDeferred = async(Dispatchers.IO) {
                server.awaitCallback(timeoutMs = 5_000L, expectedState = "STATE_OK")
            }

            val (badStatus, _, badBody) = withContext(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/callback?state=STATE_OK")
            }
            assertEquals(400, badStatus)
            assertTrue("Expected missing code copy, got $badBody", badBody.contains("Missing authorization code."))
            assertFalse("Missing code must not complete flow", callbackDeferred.isCompleted)

            val (goodStatus, _, _) = withContext(Dispatchers.IO) {
                httpGet("http://127.0.0.1:$port/callback?code=ok&state=STATE_OK")
            }
            val result = callbackDeferred.await()
            assertEquals(200, goodStatus)
            assertEquals("ok", result.code)
            assertEquals("STATE_OK", result.state)
        } finally {
            server.close()
        }
    }

    @Test
    fun excessConnectionsAreDroppedAndALaterCallbackStillCompletes() = runBlocking {
        val server = CallbackServer()
        val port = server.start()
        val idle = ArrayList<Socket>()
        try {
            val callbackDeferred = async(Dispatchers.IO) {
                server.awaitCallback(timeoutMs = 20_000L, expectedState = "s")
            }
            withContext(Dispatchers.IO) {
                // Idle clients hold every worker (for up to 3 s), so what follows is excess.
                repeat(8) { idle.add(Socket("127.0.0.1", port)) }
                var dropped = 0
                repeat(300) {
                    Socket("127.0.0.1", port).use { socket ->
                        socket.soTimeout = 5_000
                        val closed = try {
                            socket.getInputStream().read() == -1
                        } catch (_: java.net.SocketException) {
                            true
                        }
                        if (closed) dropped++
                    }
                }
                assertEquals(300, dropped)
            }
            assertFalse("Excess connections must not end the sign-in", callbackDeferred.isCompleted)

            idle.forEach { it.close() }
            // The workers notice the closed clients within moments; until then we are excess too.
            var status = 0
            repeat(50) {
                if (status != 200) {
                    status = try {
                        withContext(Dispatchers.IO) { httpGet("http://127.0.0.1:$port/callback?code=c&state=s").first }
                    } catch (_: java.io.IOException) {
                        delay(50L)
                        0
                    }
                }
            }
            assertEquals(200, status)
            assertEquals("c", callbackDeferred.await().code)
        } finally {
            idle.forEach { it.close() }
            server.close()
        }
    }

    @Test
    fun throwsAuthTimeoutExceptionWhenNoCallbackArrives() = runBlocking {
        val server = CallbackServer()
        server.start()
        var timedOut = false
        try {
            server.awaitCallback(timeoutMs = 150L, expectedState = "s_timeout")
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
