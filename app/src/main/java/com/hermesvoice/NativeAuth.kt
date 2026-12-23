package com.hermesvoice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

internal fun constantTimeEquals(a: String?, b: String?): Boolean {
    if (a.isNullOrEmpty() || b.isNullOrEmpty()) return false
    return MessageDigest.isEqual(
        a.toByteArray(Charsets.UTF_8),
        b.toByteArray(Charsets.UTF_8),
    )
}

class AuthTimeoutException(
    message: String = DEFAULT_MESSAGE,
) : HermesException(message) {
    companion object {
        const val DEFAULT_MESSAGE = "Timed out waiting for browser sign-in — tap Connect to try again"
    }
}

object Pkce {
    private val random = SecureRandom()
    private val base64UrlNoPad = Base64.getUrlEncoder().withoutPadding()

    fun newVerifier(): String {
        val bytes = ByteArray(40)
        random.nextBytes(bytes)
        return base64UrlNoPad.encodeToString(bytes)
    }

    fun challengeS256(verifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(verifier.toByteArray(Charsets.US_ASCII))
        return base64UrlNoPad.encodeToString(digest)
    }

    fun newState(): String {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        val hex = StringBuilder(32)
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            hex.append(HEX_CHARS[v ushr 4])
            hex.append(HEX_CHARS[v and 0x0F])
        }
        return hex.toString()
    }

    private const val HEX_CHARS = "0123456789abcdef"
}

data class CallbackResult(
    val code: String?,
    val state: String?,
    val error: String?,
    val errorDescription: String?,
)

object CallbackParser {
    fun parse(requestLine: String): CallbackResult? {
        val trimmed = requestLine.trimEnd()
        if (trimmed.isEmpty()) return null
        val parts = trimmed.split(' ')
        if (parts.size != 3) return null
        val method = parts[0]
        val target = parts[1]
        val version = parts[2]
        if (method != "GET") return null
        if (version != "HTTP/1.1" && version != "HTTP/1.0") return null

        val withoutFragment = target.substringBefore('#')
        val qIndex = withoutFragment.indexOf('?')
        val path = if (qIndex >= 0) withoutFragment.substring(0, qIndex) else withoutFragment
        if (path != "/callback") return null

        val query = if (qIndex >= 0) withoutFragment.substring(qIndex + 1) else ""
        var code: String? = null
        var state: String? = null
        var error: String? = null
        var errorDescription: String? = null

        if (query.isNotEmpty()) {
            for (pair in query.split('&')) {
                if (pair.isEmpty()) continue
                val eq = pair.indexOf('=')
                val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
                val rawValue = if (eq >= 0) pair.substring(eq + 1) else ""
                val key = decodeQueryComponent(rawKey) ?: continue
                val value = decodeQueryComponent(rawValue)?.ifEmpty { null }
                when (key) {
                    "code" -> code = value
                    "state" -> state = value
                    "error" -> error = value
                    "error_description" -> errorDescription = value
                }
            }
        }

        return CallbackResult(
            code = code,
            state = state,
            error = error,
            errorDescription = errorDescription,
        )
    }

    private fun decodeQueryComponent(raw: String): String? = try {
        URLDecoder.decode(raw, Charsets.UTF_8.name())
    } catch (_: IllegalArgumentException) {
        null
    }
}

object NativeAuthUrls {
    fun buildRedirectUri(port: Int): String = "http://127.0.0.1:$port/callback"

    fun buildAuthorizeUrl(
        baseUrl: String,
        redirectUri: String,
        codeChallenge: String,
        state: String,
    ): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        return "$cleanBase/auth/native/authorize" +
            "?code_challenge=${encodeParam(codeChallenge)}" +
            "&code_challenge_method=S256" +
            "&redirect_uri=${encodeParam(redirectUri)}" +
            "&state=${encodeParam(state)}"
    }

    private fun encodeParam(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}

/**
 * One-shot HTTP server on 127.0.0.1 that receives the OAuth redirect to `/callback`.
 * Requests are read with hard size limits, workers and connections are capped, and the state is
 * checked in constant time before anything else in the request is trusted.
 */
class CallbackServer {
    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val activeClients: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap())
    private val workerSlots = Semaphore(MAX_CONCURRENT_WORKERS)
    private var serverSocket: ServerSocket? = null
    private var activeDeferred: CompletableDeferred<CallbackResult>? = null

    fun start(): Int {
        synchronized(lock) {
            check(serverSocket == null) { "CallbackServer already started" }
            check(!closed.get()) { "CallbackServer already closed" }
            val sock = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
            serverSocket = sock
            return sock.localPort
        }
    }

    suspend fun awaitCallback(
        timeoutMs: Long = 300_000L,
        expectedState: String,
    ): CallbackResult = withContext(Dispatchers.IO) {
        require(expectedState.isNotEmpty()) { "expectedState must not be empty" }
        val resultDeferred = CompletableDeferred<CallbackResult>()
        val sock = synchronized(lock) {
            if (closed.get()) {
                throw CancellationException("Callback server closed")
            }
            val s = serverSocket ?: throw IllegalStateException("CallbackServer has not been started")
            activeDeferred = resultDeferred
            s
        }

        val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000L

        thread(isDaemon = true, name = "hermes-callback-accept") {
            acceptLoop(sock, expectedState, resultDeferred, deadlineNs)
        }

        return@withContext try {
            withTimeout(timeoutMs) {
                resultDeferred.await()
            }
        } catch (_: TimeoutCancellationException) {
            throw AuthTimeoutException()
        } finally {
            close()
        }
    }

    fun close() {
        closed.set(true)
        val sock: ServerSocket?
        val deferred: CompletableDeferred<CallbackResult>?
        synchronized(lock) {
            sock = serverSocket
            serverSocket = null
            deferred = activeDeferred
            activeDeferred = null
        }
        sock?.let(::closeQuietly)
        val clients = activeClients.toList()
        activeClients.clear()
        clients.forEach(::closeQuietly)
        deferred?.completeExceptionally(CancellationException("Callback server closed"))
    }

    private fun acceptLoop(
        sock: ServerSocket,
        expectedState: String,
        resultDeferred: CompletableDeferred<CallbackResult>,
        deadlineNs: Long,
    ) {
        var acceptedCount = 0
        while (!closed.get() && !resultDeferred.isCompleted) {
            val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) {
                resultDeferred.completeExceptionally(AuthTimeoutException())
                return
            }

            val client = try {
                sock.soTimeout = remainingMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
                sock.accept()
            } catch (_: SocketTimeoutException) {
                resultDeferred.completeExceptionally(AuthTimeoutException())
                return
            } catch (e: SocketException) {
                failListener(resultDeferred, e, "socket error")
                return
            } catch (e: IOException) {
                failListener(resultDeferred, e, "I/O error")
                return
            }

            acceptedCount++
            if (acceptedCount > MAX_ACCEPTED_CONNECTIONS) {
                closeQuietly(client)
                resultDeferred.completeExceptionally(
                    HermesException("Too many callback connections — tap Connect to try again"),
                )
                return
            }

            if (!workerSlots.tryAcquire()) {
                closeQuietly(client)
                continue
            }

            activeClients.add(client)
            if (closed.get() || resultDeferred.isCompleted) {
                releaseClient(client)
                return
            }

            try {
                thread(isDaemon = true, name = "hermes-callback-worker") {
                    try {
                        handleClient(client, expectedState, resultDeferred, deadlineNs)
                    } finally {
                        workerSlots.release()
                    }
                }
            } catch (_: Throwable) {
                releaseClient(client)
            }
        }
    }

    /** Ends the wait with a listener error, or as a cancellation if [close] caused it. */
    private fun failListener(
        resultDeferred: CompletableDeferred<CallbackResult>,
        e: IOException,
        fallbackDetail: String,
    ) {
        if (resultDeferred.isCompleted) return
        if (closed.get()) {
            resultDeferred.completeExceptionally(CancellationException("Callback server closed", e))
        } else {
            resultDeferred.completeExceptionally(
                HermesException("Callback listener failed: ${e.message ?: fallbackDetail}", e),
            )
        }
    }

    /** Undoes [acceptLoop]'s bookkeeping for a client that never got a worker thread. */
    private fun releaseClient(client: Socket) {
        activeClients.remove(client)
        workerSlots.release()
        closeQuietly(client)
    }

    private fun handleClient(
        client: Socket,
        expectedState: String,
        resultDeferred: CompletableDeferred<CallbackResult>,
        deadlineNs: Long,
    ) {
        var completedResult: CallbackResult? = null
        try {
            client.use { conn ->
                val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)
                conn.soTimeout = remainingMs.coerceAtMost(CLIENT_READ_TIMEOUT_MS).toInt().coerceAtLeast(1)
                val out = conn.getOutputStream()
                completedResult = serveRequest(conn.getInputStream(), out, expectedState)
            }
        } catch (_: Throwable) {
            // Worker threads must not crash if the socket is closed concurrently.
        } finally {
            activeClients.remove(client)
        }

        val result = completedResult
        if (result != null && resultDeferred.complete(result)) {
            close()
        }
    }

    /**
     * Reads one request and answers it. Returns the callback result that ends the sign-in wait
     * (an authenticated code or OAuth error), or null when the request must be ignored.
     */
    private fun serveRequest(input: InputStream, out: OutputStream, expectedState: String): CallbackResult? {
        val requestLine = when (val read = readBoundedRequestLine(input)) {
            RequestReadResult.Empty -> return null
            RequestReadResult.TooLarge -> {
                respondQuietly(out, "400 Bad Request", CONTENT_TYPE_TEXT, "Request too large")
                return null
            }
            is RequestReadResult.Line -> read.requestLine
        }

        val parsed = CallbackParser.parse(requestLine)
        if (parsed == null) {
            respondQuietly(out, "404 Not Found", CONTENT_TYPE_TEXT, "Not found")
            return null
        }

        // Validate state in constant time BEFORE inspecting error or code so an unauthenticated
        // local caller cannot spoof errors or abort an in-progress sign-in.
        if (!constantTimeEquals(parsed.state, expectedState)) {
            respondQuietly(out, "400 Bad Request", CONTENT_TYPE_HTML, INVALID_STATE_HTML)
            return null
        }

        return when {
            !parsed.error.isNullOrBlank() -> {
                respondQuietly(out, "200 OK", CONTENT_TYPE_HTML, ERROR_HTML)
                parsed
            }
            parsed.code.isNullOrBlank() -> {
                respondQuietly(out, "400 Bad Request", CONTENT_TYPE_HTML, MISSING_CODE_HTML)
                null
            }
            else -> {
                respondQuietly(out, "200 OK", CONTENT_TYPE_HTML, SUCCESS_HTML)
                parsed
            }
        }
    }

    private sealed interface RequestReadResult {
        data class Line(val requestLine: String) : RequestReadResult
        data object Empty : RequestReadResult
        data object TooLarge : RequestReadResult
    }

    /** Reads the request line (max [MAX_LINE_BYTES]) and drains headers (max [MAX_HEADER_BYTES] total). */
    private fun readBoundedRequestLine(input: InputStream): RequestReadResult {
        val bis = BufferedInputStream(input, MAX_LINE_BYTES)
        val lineBytes = ByteArray(MAX_LINE_BYTES)
        var lineLen = 0
        var totalBytes = 0
        var sawLineEnd = false

        while (true) {
            if (totalBytes >= MAX_HEADER_BYTES) {
                return RequestReadResult.TooLarge
            }
            val b = try {
                bis.read()
            } catch (_: IOException) {
                return RequestReadResult.Empty
            }
            if (b == -1) {
                break
            }
            totalBytes++
            if (b == '\n'.code) {
                sawLineEnd = true
                break
            }
            if (lineLen >= MAX_LINE_BYTES) {
                return RequestReadResult.TooLarge
            }
            lineBytes[lineLen++] = b.toByte()
        }

        if (lineLen == 0 && !sawLineEnd) {
            return RequestReadResult.Empty
        }
        if (lineLen > 0 && lineBytes[lineLen - 1] == '\r'.code.toByte()) {
            lineLen--
        }
        val requestLine = String(lineBytes, 0, lineLen, Charsets.ISO_8859_1)
        if (requestLine.isEmpty()) {
            return RequestReadResult.Empty
        }

        if (sawLineEnd) {
            drainHeaders(bis, totalBytes)
        }
        return RequestReadResult.Line(requestLine)
    }

    /** Consumes the header block (bounded) so the browser does not see a TCP RST on close. */
    private fun drainHeaders(bis: BufferedInputStream, alreadyRead: Int) {
        var totalBytes = alreadyRead
        var headerLineLen = 0
        try {
            while (totalBytes < MAX_HEADER_BYTES) {
                val b = bis.read()
                if (b == -1) break
                totalBytes++
                if (b == '\n'.code) {
                    if (headerLineLen == 0) break
                    headerLineLen = 0
                } else if (b != '\r'.code) {
                    headerLineLen++
                    if (headerLineLen > MAX_LINE_BYTES) break
                }
            }
        } catch (_: IOException) {
            // Best effort: the response is still written.
        }
    }

    /** Writes a complete `Connection: close` response; the browser may already have gone away. */
    private fun respondQuietly(
        out: OutputStream,
        status: String,
        contentType: String,
        body: String,
    ) {
        try {
            val bodyBytes = body.toByteArray(Charsets.UTF_8)
            val header = "HTTP/1.1 $status\r\n" +
                "Content-Type: $contentType\r\n" +
                "Content-Length: ${bodyBytes.size}\r\n" +
                "Connection: close\r\n\r\n"
            out.write(header.toByteArray(Charsets.ISO_8859_1))
            out.write(bodyBytes)
            out.flush()
        } catch (_: IOException) {
        }
    }

    private fun closeQuietly(closeable: Closeable) {
        try {
            closeable.close()
        } catch (_: IOException) {
        }
    }

    companion object {
        private const val CLIENT_READ_TIMEOUT_MS = 3_000L
        private const val MAX_LINE_BYTES = 2_048
        private const val MAX_HEADER_BYTES = 8_192
        private const val MAX_CONCURRENT_WORKERS = 8
        private const val MAX_ACCEPTED_CONNECTIONS = 256

        private const val CONTENT_TYPE_TEXT = "text/plain; charset=utf-8"
        private const val CONTENT_TYPE_HTML = "text/html; charset=utf-8"

        private val SUCCESS_HTML = htmlPage(
            heading = "Signed in",
            message = "Signed in — you can close this tab. Hermes Voice will finish connecting automatically.",
        )
        private val ERROR_HTML = htmlPage(
            heading = "Sign-in did not complete",
            message = "Sign-in did not complete — you can close this tab and return to Hermes Voice.",
        )
        private val INVALID_STATE_HTML = htmlPage(
            heading = "Invalid sign-in state",
            message = "Invalid sign-in state.",
        )
        private val MISSING_CODE_HTML = htmlPage(
            heading = "Missing authorization code",
            message = "Missing authorization code.",
        )

        /** Static page; [heading] and [message] are constants, never request data. */
        private fun htmlPage(heading: String, message: String): String =
            "<!doctype html><html><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                "<title>Hermes Voice</title></head>" +
                "<body style=\"font-family:sans-serif;padding:24px;max-width:480px;margin:0 auto\">" +
                "<h1>$heading</h1>" +
                "<p>$message</p>" +
                "</body></html>"
    }
}
