package com.hermesvoice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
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
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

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

class CallbackServer {
    private val lock = Any()
    private val closed = AtomicBoolean(false)
    private val activeClients: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap())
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

    suspend fun awaitCallback(timeoutMs: Long = 300_000L): CallbackResult = withContext(Dispatchers.IO) {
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
            acceptLoop(sock, resultDeferred, deadlineNs)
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

    private fun acceptLoop(
        sock: ServerSocket,
        resultDeferred: CompletableDeferred<CallbackResult>,
        deadlineNs: Long,
    ) {
        while (!closed.get() && !resultDeferred.isCompleted) {
            val remainingMs = (deadlineNs - System.nanoTime()) / 1_000_000L
            if (remainingMs <= 0L) {
                resultDeferred.completeExceptionally(AuthTimeoutException())
                return
            }

            try {
                sock.soTimeout = remainingMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt().coerceAtLeast(1)
            } catch (e: SocketException) {
                if (!resultDeferred.isCompleted) {
                    if (closed.get()) {
                        resultDeferred.completeExceptionally(CancellationException("Callback server closed", e))
                    } else {
                        resultDeferred.completeExceptionally(
                            HermesException("Callback listener failed: ${e.message ?: "socket error"}", e),
                        )
                    }
                }
                return
            }

            val client = try {
                sock.accept()
            } catch (_: SocketTimeoutException) {
                resultDeferred.completeExceptionally(AuthTimeoutException())
                return
            } catch (e: SocketException) {
                if (!resultDeferred.isCompleted) {
                    if (closed.get()) {
                        resultDeferred.completeExceptionally(CancellationException("Callback server closed", e))
                    } else {
                        resultDeferred.completeExceptionally(
                            HermesException("Callback listener failed: ${e.message ?: "socket error"}", e),
                        )
                    }
                }
                return
            } catch (e: IOException) {
                if (!resultDeferred.isCompleted) {
                    if (closed.get()) {
                        resultDeferred.completeExceptionally(CancellationException("Callback server closed", e))
                    } else {
                        resultDeferred.completeExceptionally(
                            HermesException("Callback listener failed: ${e.message ?: "I/O error"}", e),
                        )
                    }
                }
                return
            }

            activeClients.add(client)
            if (closed.get() || resultDeferred.isCompleted) {
                activeClients.remove(client)
                try {
                    client.close()
                } catch (_: IOException) {
                }
                return
            }

            thread(isDaemon = true, name = "hermes-callback-worker") {
                handleClient(client, resultDeferred, deadlineNs)
            }
        }
    }

    private fun handleClient(
        client: Socket,
        resultDeferred: CompletableDeferred<CallbackResult>,
        deadlineNs: Long,
    ) {
        var completedResult: CallbackResult? = null
        try {
            client.use { conn ->
                val remainingMs = ((deadlineNs - System.nanoTime()) / 1_000_000L).coerceAtLeast(1L)
                conn.soTimeout = remainingMs.coerceAtMost(CLIENT_READ_TIMEOUT_MS).toInt().coerceAtLeast(1)

                val reader = BufferedReader(InputStreamReader(conn.getInputStream(), Charsets.ISO_8859_1))
                val requestLine = try {
                    reader.readLine()
                } catch (_: IOException) {
                    null
                } ?: return

                // Drain request headers before writing the response so the browser does not see a TCP RST.
                try {
                    while (true) {
                        val line = reader.readLine()
                        if (line.isNullOrEmpty()) break
                    }
                } catch (_: IOException) {
                }

                val parsed = CallbackParser.parse(requestLine)
                val out = conn.getOutputStream()
                if (parsed == null) {
                    try {
                        writeHttpResponse(
                            out = out,
                            status = "404 Not Found",
                            contentType = "text/plain; charset=utf-8",
                            body = "Not found",
                        )
                    } catch (_: IOException) {
                    }
                    return
                }

                val html = if (parsed.error != null) ERROR_HTML else SUCCESS_HTML
                try {
                    writeHttpResponse(
                        out = out,
                        status = "200 OK",
                        contentType = "text/html; charset=utf-8",
                        body = html,
                    )
                } catch (_: IOException) {
                }
                completedResult = parsed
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
        try {
            sock?.close()
        } catch (_: IOException) {
        }
        val clients = activeClients.toList()
        activeClients.clear()
        for (client in clients) {
            try {
                client.close()
            } catch (_: IOException) {
            }
        }
        deferred?.completeExceptionally(CancellationException("Callback server closed"))
    }

    private fun writeHttpResponse(
        out: OutputStream,
        status: String,
        contentType: String,
        body: String,
    ) {
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val header = "HTTP/1.1 $status\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${bodyBytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        out.write(header.toByteArray(Charsets.ISO_8859_1))
        out.write(bodyBytes)
        out.flush()
    }

    companion object {
        private const val CLIENT_READ_TIMEOUT_MS = 3_000L

        private const val SUCCESS_HTML =
            "<!doctype html><html><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                "<title>Hermes Voice</title></head>" +
                "<body style=\"font-family:sans-serif;padding:24px;max-width:480px;margin:0 auto\">" +
                "<h1>Signed in</h1>" +
                "<p>Signed in — you can close this tab. Hermes Voice will finish connecting automatically.</p>" +
                "</body></html>"

        private const val ERROR_HTML =
            "<!doctype html><html><head><meta charset=\"utf-8\">" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
                "<title>Hermes Voice</title></head>" +
                "<body style=\"font-family:sans-serif;padding:24px;max-width:480px;margin:0 auto\">" +
                "<h1>Sign-in did not complete</h1>" +
                "<p>Sign-in did not complete — you can close this tab and return to Hermes Voice.</p>" +
                "</body></html>"
    }
}
