package com.hermesvoice

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

open class HermesException(message: String, cause: Throwable? = null) : Exception(message, cause)

data class TtsAudio(
    val bytes: ByteArray,
    val extension: String,
)

/**
 * Talks to the Hermes server: native sign-in token exchange/refresh, the audio REST endpoints and
 * one prompt turn per call over the gateway JSON-RPC WebSocket.
 */
class HermesClient(
    private val settings: SettingsStore,
) {
    /** Serialises refreshes: the refresh token rotates, so two concurrent refreshes would race. */
    private val refreshMutex = Mutex()

    // Redirects are never followed so a bearer token cannot be forwarded to another origin.
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val audioHttpClient: OkHttpClient = httpClient.newBuilder()
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    // OkHttp WebSocket readTimeout=0 keeps the socket open across long turns; ping keeps NAT alive.
    private val wsClient: OkHttpClient = httpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    // ---- Sign-in ---------------------------------------------------------------------------

    /** One-time exchange of the loopback authorization [code] for tokens (PKCE [codeVerifier]). */
    suspend fun exchangeNativeCode(code: String, codeVerifier: String) {
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("code", code)
                .put("code_verifier", codeVerifier)
            val response = executeRaw(
                httpClient,
                jsonRequest("${settings.normalizedBaseUrl()}/auth/native/token", body = body.toString()),
            )
            if (!response.isSuccessful) {
                throw HermesException(extractError(response.code, response.body, "Sign-in failed"))
            }
            val json = parseJsonOrNull(response.body)
                ?: throw HermesException("Invalid response from token exchange")
            if (json.optNonNullString("access_token").isEmpty()) {
                throw HermesException("Server returned no access token")
            }
            storeTokens(json)
            fetchAccountLabel()
        }
    }

    fun connectionSummary(): String =
        settings.accountLabel.trim().ifBlank { DEFAULT_CONNECTION_LABEL }

    suspend fun testConnection(): String {
        checkVoiceConfig()
        if (settings.accountLabel.isBlank()) {
            fetchAccountLabel()
        }
        return connectionSummary()
    }

    // ---- REST endpoints --------------------------------------------------------------------

    suspend fun checkVoiceConfig(): JSONObject = withContext(Dispatchers.IO) {
        val base = settings.normalizedBaseUrl()
        val body = executeAuthenticated(httpClient) { accessToken ->
            jsonRequest("$base/api/audio/voice-config", accessToken = accessToken)
        }
        parseOkResponse(body, "Invalid response from voice-config", "Voice config unavailable")
    }

    suspend fun transcribe(wavBytes: ByteArray): String = withContext(Dispatchers.IO) {
        val base = settings.normalizedBaseUrl()
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val payload = JSONObject()
            .put("data_url", "data:audio/wav;base64,$b64")
            .put("mime_type", "audio/wav")
            .toString()
        val body = executeAuthenticated(audioHttpClient) { accessToken ->
            jsonRequest("$base/api/audio/transcribe", payload, accessToken)
        }
        parseOkResponse(body, "Invalid STT response", "Transcription failed")
            .optNonNullString("transcript")
    }

    suspend fun speak(text: String): TtsAudio = withContext(Dispatchers.IO) {
        val base = settings.normalizedBaseUrl()
        val payload = JSONObject().put("text", text).toString()
        val body = executeAuthenticated(audioHttpClient) { accessToken ->
            jsonRequest("$base/api/audio/speak", payload, accessToken)
        }
        val json = parseOkResponse(body, "Invalid TTS response", "Speech synthesis failed")
        decodeDataUrl(json.optNonNullString("data_url"))
    }

    private suspend fun fetchWsTicket(): String {
        val base = settings.normalizedBaseUrl()
        val body = executeAuthenticated(httpClient) { accessToken ->
            jsonRequest("$base/api/auth/ws-ticket", "{}", accessToken)
        }
        val json = parseJsonOrNull(body)
            ?: throw HermesException("Invalid response from ws-ticket")
        val ticket = json.optNonNullString("ticket")
        if (ticket.isEmpty()) {
            throw HermesException("Missing WebSocket ticket")
        }
        return ticket
    }

    // ---- Agent turn over the gateway WebSocket ---------------------------------------------

    /**
     * Sends [promptText] in the saved (or a new) gateway session and returns the final reply.
     * [onDelta] receives the accumulated streamed text so far; [onStatus] short status hints.
     */
    suspend fun runTurn(
        promptText: String,
        onDelta: (String) -> Unit = {},
        onStatus: (String) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        val ticket = fetchWsTicket()
        val encodedTicket = URLEncoder.encode(ticket, "UTF-8")
        val wsRequest = Request.Builder()
            .url("${settings.webSocketBaseUrl()}/api/ws?ticket=$encodedTicket")
            .build()

        val gateway = GatewayConnection(onDelta, onStatus)
        gateway.open(wsClient, wsRequest)
        try {
            gateway.awaitReady(GATEWAY_READY_TIMEOUT_MS)
            // Advertise client capabilities before session calls (FIFO over the WebSocket).
            gateway.send("client.capabilities", JSONObject().put("server_requests", true))
            val sessionId = resumeSavedSession(gateway) ?: createSession(gateway)
            val reply = submitPrompt(gateway, sessionId, promptText)
            if (reply.isBlank()) {
                throw HermesException("Hermes returned an empty reply")
            }
            reply
        } finally {
            gateway.close()
        }
    }

    /** Returns the saved session id if the gateway still knows it; otherwise forgets it. */
    private suspend fun resumeSavedSession(gateway: GatewayConnection): String? {
        val savedSessionId = settings.sessionId.trim()
        if (savedSessionId.isEmpty()) return null
        try {
            val response = gateway.call(
                method = "session.resume",
                params = JSONObject().put("session_id", savedSessionId),
                timeoutMs = RPC_TIMEOUT_MS,
            )
            val result = response.optJSONObject("result")
            if (!hasRpcError(response) && result?.optString("session_id") == savedSessionId) {
                return savedSessionId
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Resume failure is not fatal: fall through and start a fresh session.
        }
        settings.clearSession()
        return null
    }

    private suspend fun createSession(gateway: GatewayConnection): String {
        val params = JSONObject()
            .put("source", "tui")
            .put("request_id", uuid4Hex())
            .put(
                "client",
                JSONObject()
                    .put("name", CLIENT_NAME)
                    .put("version", CLIENT_PROTOCOL_VERSION)
            )
        val response = gateway.call("session.create", params, RPC_TIMEOUT_MS)
        if (hasRpcError(response)) {
            throw HermesException(extractRpcError(response, "Failed to create session"))
        }
        val sessionId = response.optJSONObject("result")?.optString("session_id", "").orEmpty()
        if (sessionId.isEmpty()) {
            throw HermesException("Gateway returned no session_id")
        }
        settings.sessionId = sessionId
        return sessionId
    }

    /** Submits the prompt and waits for the streamed reply; the turn timeout starts at submit. */
    private suspend fun submitPrompt(
        gateway: GatewayConnection,
        sessionId: String,
        promptText: String,
    ): String = try {
        withTimeout(TURN_TIMEOUT_MS) {
            val params = JSONObject()
                .put("session_id", sessionId)
                .put("text", promptText)
                .put("submission_id", uuid4Hex())
            val response = gateway.call("prompt.submit", params, RPC_TIMEOUT_MS)
            if (hasRpcError(response)) {
                throw HermesException(extractRpcError(response, "Prompt rejected"))
            }
            gateway.awaitReply()
        }
    } catch (e: TimeoutCancellationException) {
        throw HermesException("Hermes took too long to answer", e)
    }

    // ---- Tokens ----------------------------------------------------------------------------

    private fun storeTokens(json: JSONObject) {
        val accessToken = json.optNonNullString("access_token")
        if (accessToken.isNotBlank()) {
            settings.accessToken = accessToken
        }
        val refreshToken = json.optNonNullString("refresh_token")
        if (refreshToken.isNotBlank()) {
            settings.refreshToken = refreshToken
        }
        val provider = json.optNonNullString("provider")
        if (provider.isNotBlank()) {
            settings.tokenProvider = provider
        }
        settings.tokenExpiresAt = if (json.has("expires_at") && !json.isNull("expires_at")) {
            json.optLong("expires_at", 0L)
        } else {
            0L
        }
    }

    private suspend fun fetchAccountLabel() = withContext(Dispatchers.IO) {
        val accessToken = settings.accessToken.trim()
        if (accessToken.isEmpty()) return@withContext
        try {
            val response = executeRaw(
                httpClient,
                jsonRequest("${settings.normalizedBaseUrl()}/api/auth/me", accessToken = accessToken),
            )
            if (!response.isSuccessful) return@withContext
            val json = parseJsonOrNull(response.body) ?: return@withContext
            val primary = json.optNonNullString("email")
                .ifBlank { json.optNonNullString("display_name") }
                .ifBlank { json.optNonNullString("user_id") }
            val provider = json.optNonNullString("provider")
                .ifBlank { settings.tokenProvider.trim() }
            val label = formatAccountLabel(primary, provider)
            if (label.isNotBlank()) {
                settings.accountLabel = label
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the previous account label if /api/auth/me fails.
        }
    }

    private fun isTokenExpiringOrMissing(): Boolean {
        if (settings.accessToken.isBlank()) return true
        val expiresAt = settings.tokenExpiresAt
        if (expiresAt <= 0L) return false
        val nowSec = System.currentTimeMillis() / 1000L
        return expiresAt <= nowSec + EXPIRY_LEEWAY_SECONDS
    }

    private suspend fun ensureFreshAccessToken(): String {
        if (!isTokenExpiringOrMissing()) {
            return settings.accessToken
        }
        val refreshed = refreshMutex.withLock {
            // Re-check under the lock: another coroutine may have refreshed meanwhile.
            !isTokenExpiringOrMissing() || performRefreshLocked()
        }
        val accessToken = settings.accessToken
        if (!refreshed || accessToken.isBlank()) {
            expireSession()
        }
        return accessToken
    }

    private suspend fun refreshAuthAfter401(failedAccessToken: String): Boolean =
        refreshMutex.withLock {
            // Single-flight: if another coroutine already rotated the token, reuse it instead of
            // sending a second refresh with a rotating refresh token.
            val current = settings.accessToken
            (current.isNotBlank() && current != failedAccessToken) || performRefreshLocked()
        }

    /** Must be called with [refreshMutex] held. */
    private fun performRefreshLocked(): Boolean {
        val refreshToken = settings.refreshToken.trim()
        if (refreshToken.isEmpty()) {
            return false
        }
        val body = JSONObject()
            .put("refresh_token", refreshToken)
            .put("provider", settings.tokenProvider)
        val response = executeRaw(
            httpClient,
            jsonRequest("${settings.normalizedBaseUrl()}/auth/native/refresh", body = body.toString()),
        )
        return when {
            response.isSuccessful -> {
                val json = parseJsonOrNull(response.body)
                    ?: throw HermesException("Invalid response from token refresh")
                if (json.optNonNullString("access_token").isEmpty()) {
                    throw HermesException("Server returned no access token on refresh")
                }
                storeTokens(json)
                true
            }
            response.code == 400 || response.code == 401 -> {
                settings.clearAuth()
                false
            }
            else -> throw HermesException(
                "Could not reach server: ${extractError(response.code, response.body, "HTTP ${response.code}")}"
            )
        }
    }

    private fun expireSession(): Nothing {
        settings.clearAuth()
        throw HermesException(SESSION_EXPIRED_MESSAGE)
    }

    // ---- HTTP plumbing ---------------------------------------------------------------------

    /**
     * Runs an authenticated request, refreshing once (single-flight) and retrying on HTTP 401.
     * Returns the response body of a successful response.
     */
    private suspend fun executeAuthenticated(
        client: OkHttpClient,
        buildRequest: (accessToken: String) -> Request,
    ): String {
        val accessToken = ensureFreshAccessToken()
        var response = executeRaw(client, buildRequest(accessToken))
        if (response.code == 401) {
            val refreshed = refreshAuthAfter401(accessToken)
            val newAccessToken = settings.accessToken
            if (!refreshed || newAccessToken.isBlank()) {
                expireSession()
            }
            response = executeRaw(client, buildRequest(newAccessToken))
            if (response.code == 401) {
                expireSession()
            }
        }
        if (!response.isSuccessful) {
            throw HermesException(extractError(response.code, response.body, "Request failed"))
        }
        return response.body
    }

    private class RawResponse(
        val code: Int,
        val isSuccessful: Boolean,
        val body: String,
    )

    private fun executeRaw(client: OkHttpClient, request: Request): RawResponse {
        return try {
            client.newCall(request).execute().use { response ->
                RawResponse(
                    code = response.code,
                    isSuccessful = response.isSuccessful,
                    body = response.body?.string().orEmpty(),
                )
            }
        } catch (e: IOException) {
            throw HermesException("Could not reach server: ${e.message ?: "network error"}", e)
        }
    }

    /** JSON request: POST when [body] is given, GET otherwise; bearer auth when [accessToken] is given. */
    private fun jsonRequest(url: String, body: String? = null, accessToken: String? = null): Request {
        val builder = Request.Builder().url(url)
        if (body != null) builder.post(body.toRequestBody(JSON_MEDIA_TYPE)) else builder.get()
        builder.header("Accept", "application/json")
        if (accessToken != null) builder.header("Authorization", "Bearer $accessToken")
        return builder.build()
    }

    /** Parses an audio-API body, turning `{"ok": false, ...}` into a [HermesException]. */
    private fun parseOkResponse(body: String, invalidMessage: String, failureMessage: String): JSONObject {
        val json = parseJsonOrNull(body) ?: throw HermesException(invalidMessage)
        if (json.has("ok") && !json.optBoolean("ok", true)) {
            throw HermesException(extractError(200, body, failureMessage))
        }
        return json
    }

    private fun extractError(code: Int, body: String, fallback: String): String {
        val json = parseJsonOrNull(body)
        val detail = json?.optNonNullString("detail").orEmpty()
            .ifEmpty { json?.optNonNullString("error").orEmpty() }
            .ifEmpty { json?.optNonNullString("message").orEmpty() }
        return when {
            detail.isNotEmpty() -> detail
            code == 429 -> "Rate limited (429)"
            code > 0 -> "$fallback (HTTP $code)"
            else -> fallback
        }
    }

    companion object {
        const val SESSION_EXPIRED_MESSAGE = "Session expired — open Settings and tap Connect"

        /** Shown when signed in but the server did not provide an account name. */
        const val DEFAULT_CONNECTION_LABEL = "Connected"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val EXPIRY_LEEWAY_SECONDS = 120L
        private const val GATEWAY_READY_TIMEOUT_MS = 15_000L
        private const val RPC_TIMEOUT_MS = 15_000L
        private const val TURN_TIMEOUT_MS = 120_000L
        private const val CLIENT_NAME = "hermes-voice"
        private const val CLIENT_PROTOCOL_VERSION = "0.1.0"

        /** "primary · provider", just "primary", or "" when there is nothing to show. */
        internal fun formatAccountLabel(primary: String, provider: String): String = when {
            primary.isNotBlank() && provider.isNotBlank() -> "$primary · $provider"
            primary.isNotBlank() -> primary
            else -> ""
        }

        fun decodeDataUrl(dataUrl: String): TtsAudio {
            if (!dataUrl.startsWith("data:")) {
                throw HermesException("Invalid audio data URL")
            }
            val marker = ";base64,"
            val markerIdx = dataUrl.indexOf(marker)
            if (markerIdx < 0) {
                throw HermesException("Audio data URL is not base64")
            }
            val mime = dataUrl.substring(5, markerIdx).substringBefore(';').trim().lowercase()
            val payload = dataUrl.substring(markerIdx + marker.length)
            val bytes = try {
                Base64.decode(payload, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                throw HermesException("Invalid base64 audio payload", e)
            }
            return TtsAudio(bytes = bytes, extension = audioExtensionForMime(mime))
        }

        internal fun audioExtensionForMime(mime: String): String = when (mime) {
            "audio/mpeg", "audio/mp3" -> "mp3"
            "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
            "audio/ogg", "audio/opus" -> "ogg"
            "audio/webm" -> "webm"
            "audio/aac", "audio/mp4" -> "m4a"
            else -> "mp3"
        }
    }
}

/**
 * One gateway WebSocket for a single turn: JSON-RPC 2.0 requests from the client, `event`
 * notifications from the server (streamed reply text, run status) and the turn's final reply.
 */
private class GatewayConnection(
    private val onDelta: (String) -> Unit,
    private val onStatus: (String) -> Unit,
) : WebSocketListener() {
    private val nextRpcId = AtomicLong(0L)
    private val ready = CompletableDeferred<Unit>()
    private val reply = CompletableDeferred<String>()
    private val pendingRpc = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    private val streamedTextLock = Any()
    private val streamedText = StringBuilder()
    private lateinit var socket: WebSocket

    fun open(client: OkHttpClient, request: Request) {
        socket = client.newWebSocket(request, this)
    }

    fun close() {
        socket.close(1000, "done")
    }

    suspend fun awaitReady(timeoutMs: Long) {
        try {
            withTimeout(timeoutMs) { ready.await() }
        } catch (e: TimeoutCancellationException) {
            throw HermesException("Gateway did not become ready in time", e)
        }
    }

    suspend fun awaitReply(): String = reply.await()

    /** Sends a request without waiting for (or tracking) its response. */
    fun send(method: String, params: JSONObject) {
        if (!socket.send(requestFrame(nextRpcId.incrementAndGet(), method, params))) {
            throw HermesException("Failed to send $method")
        }
    }

    suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
        val id = nextRpcId.incrementAndGet()
        val response = CompletableDeferred<JSONObject>()
        pendingRpc[id] = response
        if (!socket.send(requestFrame(id, method, params))) {
            pendingRpc.remove(id)
            throw HermesException("Failed to send $method")
        }
        return try {
            withTimeout(timeoutMs) { response.await() }
        } catch (e: TimeoutCancellationException) {
            pendingRpc.remove(id)
            throw HermesException("Timed out waiting for $method", e)
        }
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        val frame = parseJsonOrNull(text) ?: return
        if (frame.has("method")) {
            if (frame.optString("method", "") == "event") {
                frame.optJSONObject("params")?.let(::handleEvent)
                return
            }
            if (frame.has("id") && !frame.has("result") && !frame.has("error")) {
                rejectServerRequest(webSocket, frame.get("id"))
                return
            }
        }
        if (frame.has("id") && (frame.has("result") || frame.has("error"))) {
            val id = frame.optLong("id", Long.MIN_VALUE)
            if (id != Long.MIN_VALUE) {
                pendingRpc.remove(id)?.complete(frame)
            }
        }
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        val detail = response?.let { "HTTP ${it.code}: ${it.message}" } ?: t.message
        failAll(HermesException("WebSocket error: ${detail ?: t.javaClass.simpleName}", t))
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        if (!reply.isCompleted) {
            val suffix = if (reason.isNotBlank()) ": $reason" else ""
            failAll(HermesException("Connection closed ($code$suffix)"))
        }
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        if (!reply.isCompleted) {
            failAll(HermesException("Connection closed ($code)"))
        }
    }

    private fun handleEvent(params: JSONObject) {
        val type = params.optString("type", "")
        val payload = params.optJSONObject("payload") ?: JSONObject()
        when (type) {
            "gateway.ready" -> ready.complete(Unit)
            "message.delta" -> appendStreamedText(payload.optString("text", ""))
            "message.complete" -> {
                val finalText = payload.optString("text", "").ifEmpty { streamedTextSoFar() }
                reply.complete(finalText)
            }
            "run.failed", "run.cancelled" -> {
                val message = payload.optString("error", "")
                    .ifBlank { payload.optString("message", "") }
                    .ifBlank { streamedTextSoFar() }
                    .ifBlank { if (type == "run.cancelled") "Run cancelled" else "Run failed" }
                reply.completeExceptionally(HermesException(message))
            }
            "tool.start" -> onStatus("Working…")
        }
    }

    private fun appendStreamedText(chunk: String) {
        if (chunk.isEmpty()) return
        val snapshot = synchronized(streamedTextLock) {
            streamedText.append(chunk)
            streamedText.toString()
        }
        onDelta(snapshot)
    }

    private fun streamedTextSoFar(): String = synchronized(streamedTextLock) { streamedText.toString() }

    /** Server->client JSON-RPC requests are not supported: reply immediately so the agent fails fast. */
    private fun rejectServerRequest(webSocket: WebSocket, id: Any) {
        val response = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put(
                "error",
                JSONObject()
                    .put("code", -32601)
                    .put("message", "not supported by hermes-voice")
            )
        webSocket.send(response.toString())
    }

    private fun failAll(error: Throwable) {
        if (!ready.isCompleted) ready.completeExceptionally(error)
        if (!reply.isCompleted) reply.completeExceptionally(error)
        for ((_, response) in pendingRpc) {
            if (!response.isCompleted) response.completeExceptionally(error)
        }
        pendingRpc.clear()
    }

    private fun requestFrame(id: Long, method: String, params: JSONObject): String =
        JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)
            .toString()
}

private fun hasRpcError(frame: JSONObject): Boolean =
    frame.has("error") && !frame.isNull("error")

private fun extractRpcError(frame: JSONObject, fallback: String): String {
    val error = frame.optJSONObject("error") ?: return fallback
    val message = error.optNonNullString("message")
    val code = error.optInt("code", 0)
    return when {
        message.isNotEmpty() -> message
        code != 0 -> "$fallback (code $code)"
        else -> fallback
    }
}

/** Trimmed string value, or "" when the key is missing or JSON null (optString would give "null"). */
private fun JSONObject.optNonNullString(key: String): String {
    if (!has(key) || isNull(key)) return ""
    return optString(key, "").trim()
}

private fun parseJsonOrNull(text: String): JSONObject? {
    if (text.isBlank()) return null
    return try {
        JSONObject(text)
    } catch (_: Exception) {
        null
    }
}

private fun uuid4Hex(): String = UUID.randomUUID().toString().replace("-", "")
