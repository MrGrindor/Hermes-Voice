package com.hermesvoice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class CancellableCallsTest {

    private val client = OkHttpClient()

    /** One-shot HTTP server on loopback; [serve] gets the socket once the request headers are read. */
    private fun withServer(serve: (Socket) -> Unit, test: (Request) -> Unit) {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { socket ->
                        val reader = socket.getInputStream().bufferedReader()
                        while (!reader.readLine().isNullOrEmpty()) Unit
                        serve(socket)
                    }
                }
            }
            test(Request.Builder().url("http://127.0.0.1:${server.localPort}/").build())
        }
    }

    @Test
    fun returnsStatusAndBody() = withServer({
        it.getOutputStream().write("HTTP/1.1 401 No\r\nContent-Length: 2\r\n\r\nhi".toByteArray())
    }) { request ->
        val raw = runBlocking { client.newCall(request).awaitRaw() }
        assertEquals(401, raw.code)
        assertEquals("hi", raw.body)
        assertEquals(false, raw.isSuccessful)
    }

    @Test
    fun bodiesOverTheLimitAreRefused() {
        fun read(headers: String, body: String): Result<String> {
            var result: Result<String>? = null
            withServer({
                it.getOutputStream().write("HTTP/1.1 200 OK\r\n$headers\r\n$body".toByteArray())
            }) { request -> result = runCatching { runBlocking { client.newCall(request).awaitRaw(maxBytes = 5L) }.body } }
            return result!!
        }
        assertEquals("12345", read("Content-Length: 5\r\n", "12345").getOrThrow())
        for (headers in listOf("Content-Length: 6\r\n", "Connection: close\r\n")) {
            val error = read(headers, "123456").exceptionOrNull()
            assertTrue(error is HermesException)
            assertEquals("Response too large", error!!.message)
        }
    }

    @Test
    fun cancellingTheCoroutineAbortsAHungCall() {
        val received = CompletableDeferred<Unit>()
        val aborted = CompletableDeferred<Unit>()
        withServer({ socket ->
            received.complete(Unit)
            runCatching { socket.getInputStream().read() } // returns once the client hangs up
            aborted.complete(Unit)
        }) { request ->
            val call = client.newCall(request)
            runBlocking {
                withTimeout(5_000L) { // well under OkHttp's 10 s read timeout
                    val job = launch(Dispatchers.Default) { call.awaitRaw() }
                    received.await()
                    job.cancelAndJoin()
                    aborted.await()
                }
            }
            assertTrue(call.isCanceled())
        }
    }

    @Test
    fun networkFailureBecomesHermesException() = withServer({ }) { request ->
        try {
            runBlocking { client.newBuilder().retryOnConnectionFailure(false).build().newCall(request).awaitRaw() }
            fail("expected a HermesException")
        } catch (e: HermesException) {
            assertTrue(e.message!!.startsWith("Could not reach server"))
        }
    }

    @Test
    fun lateFailureOfCancelledWorkDoesNotSetState() = runBlocking {
        var state = "new recording"
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val old = async(Dispatchers.Default) {
            try {
                // Fails with an ordinary exception after the cancellation, like a late socket timeout.
                withContext(NonCancellable) {
                    started.complete(Unit)
                    release.await()
                }
                throw HermesException("timeout")
            } catch (e: Exception) {
                rethrowIfCancelled(e)
                state = "Error"
            }
        }
        started.await()
        old.cancel()
        release.complete(Unit)
        old.join()
        assertEquals("new recording", state)
        assertTrue(old.isCancelled)
    }

    @Test
    fun failureOfActiveWorkIsHandled() = runBlocking {
        rethrowIfCancelled(HermesException("boom")) // returns: the caller reports the error
        try {
            rethrowIfCancelled(CancellationException("stop"))
            fail("expected cancellation")
        } catch (_: CancellationException) {
        }
    }
}
