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

data class TokenPayload(
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String,
    val expiresAt: Long,
    val provider: String,
    val userId: String,
)

class HermesClient(
    private val settings: SettingsStore,
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val refreshMutex = Mutex()

    private val baseHttpClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    private val audioHttpClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    // OkHttp WebSocket readTimeout=0 keeps the socket open across long turns; ping keeps NAT alive.
    private val wsClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    suspend fun exchangeNativeCode(code: String, codeVerifier: String): TokenPayload =
        withContext(Dispatchers.IO) {
            val base = settings.normalizedBaseUrl()
            val bodyJson = JSONObject()
                .put("code", code)
                .put("code_verifier", codeVerifier)

            val request = Request.Builder()
                .url("$base/auth/native/token")
                .post(bodyJson.toString().toRequestBody(jsonMediaType))
                .header("Accept", "application/json")
                .build()

            val response = executeRaw(baseHttpClient, request)
            if (!response.isSuccessful) {
                throw HermesException(extractError(response.code, response.body, "Sign-in failed"))
            }
            val json = parseJsonOrNull(response.body)
                ?: throw HermesException("Invalid response from token exchange")
            val payload = parseTokenPayload(json)
            storeTokens(json)
            fetchAccountLabel()
            payload
        }

    suspend fun refreshAuth(): Boolean = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            performRefreshLocked()
        }
    }

    fun connectionSummary(): String =
        settings.accountLabel.trim().ifBlank { "Connected" }

    suspend fun fetchWsTicket(): String = withContext(Dispatchers.IO) {
        val base = settings.normalizedBaseUrl()
        val body = executeAuthenticated(baseHttpClient) { token ->
            Request.Builder()
                .url("$base/api/auth/ws-ticket")
                .post("{}".toRequestBody(jsonMediaType))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $token")
                .build()
        }
        val json = parseJsonOrNull(body)
            ?: throw HermesException("Invalid response from ws-ticket")
        val ticket = json.optNonNullString("ticket")
        if (ticket.isEmpty()) {
            throw HermesException("Missing WebSocket ticket")
        }
        ticket
    }

    suspend fun checkVoiceConfig(): JSONObject = withContext(Dispatchers.IO) {
        val base = settings.normalizedBaseUrl()
        val body = executeAuthenticated(baseHttpClient) { token ->
            Request.Builder()
                .url("$base/api/audio/voice-config")
                .get()
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $token")
                .build()
        }
        val json = parseJsonOrNull(body)
            ?: throw HermesException("Invalid response from voice-config")
        if (json.has("ok") && !json.optBoolean("ok", true)) {
            throw HermesException(extractError(200, body, "Voice config unavailable"))
        }
        json
    }

    suspend fun testConnection(): String {
        checkVoiceConfig()
        if (settings.accountLabel.isBlank()) {
            fetchAccountLabel()
        }
        return connectionSummary()
    }

    suspend fun transcribe(wavBytes: ByteArray): String = withContext(Dispatchers.IO) {
        val base = settings.normalizedBaseUrl()
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val payload = JSONObject()
            .put("data_url", "data:audio/wav;base64,$b64")
            .put("mime_type", "audio/wav")
            .toString()

        val body = executeAuthenticated(audioHttpClient) { token ->
            Request.Builder()
                .url("$base/api/audio/transcribe")
                .post(payload.toRequestBody(jsonMediaType))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $token")
                .build()
        }
        val json = parseJsonOrNull(body)
            ?: throw HermesException("Invalid STT response")
        if (json.has("ok") && !json.optBoolean("ok", true)) {
            throw HermesException(extractError(200, body, "Transcription failed"))
        }
        json.optNonNullString("transcript")
    }

    suspend fun speak(text: String): TtsAudio = withContext(Dispatchers.IO) {
        val base = settings.normalizedBaseUrl()
        val payload = JSONObject().put("text", text).toString()

        val body = executeAuthenticated(audioHttpClient) { token ->
            Request.Builder()
                .url("$base/api/audio/speak")
                .post(payload.toRequestBody(jsonMediaType))
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $token")
                .build()
        }
        val json = parseJsonOrNull(body)
            ?: throw HermesException("Invalid TTS response")
        if (json.has("ok") && !json.optBoolean("ok", true)) {
            throw HermesException(extractError(200, body, "Speech synthesis failed"))
        }
        val dataUrl = json.optNonNullString("data_url")
        decodeDataUrl(dataUrl)
    }

    suspend fun runTurn(
        promptText: String,
        onDelta: (String) -> Unit = {},
        onStatus: (String) -> Unit = {},
    ): String = withContext(Dispatchers.IO) {
        val ticket = fetchWsTicket()
        val wsBase = settings.webSocketBaseUrl()
        val encodedTicket = URLEncoder.encode(ticket, "UTF-8")
        val wsRequest = Request.Builder()
            .url("$wsBase/api/ws?ticket=$encodedTicket")
            .build()

        val idGen = AtomicLong(0L)
        val gatewayReady = CompletableDeferred<Unit>()
        val pendingRpc = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
        val turnResult = CompletableDeferred<String>()
        val deltaLock = Any()
        val accumulated = StringBuilder()

        fun failAll(ex: Throwable) {
            if (!gatewayReady.isCompleted) gatewayReady.completeExceptionally(ex)
            if (!turnResult.isCompleted) turnResult.completeExceptionally(ex)
            for ((_, deferred) in pendingRpc) {
                if (!deferred.isCompleted) deferred.completeExceptionally(ex)
            }
            pendingRpc.clear()
        }

        val listener = object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = parseJsonOrNull(text) ?: return

                if (frame.has("method")) {
                    val method = frame.optString("method", "")
                    if (method == "event") {
                        val params = frame.optJSONObject("params") ?: return
                        val type = params.optString("type", "")
                        val payload = params.optJSONObject("payload") ?: JSONObject()
                        when (type) {
                            "gateway.ready" -> {
                                gatewayReady.complete(Unit)
                            }
                            "message.delta" -> {
                                val chunk = payload.optString("text", "")
                                if (chunk.isNotEmpty()) {
                                    val snapshot = synchronized(deltaLock) {
                                        accumulated.append(chunk)
                                        accumulated.toString()
                                    }
                                    onDelta(snapshot)
                                }
                            }
                            "message.complete" -> {
                                val fallback = synchronized(deltaLock) { accumulated.toString() }
                                val finalText = payload.optString("text", "").ifEmpty { fallback }
                                turnResult.complete(finalText)
                            }
                            "run.failed", "run.cancelled" -> {
                                val fallback = synchronized(deltaLock) { accumulated.toString() }
                                val errText = payload.optString("error", "")
                                    .ifBlank { payload.optString("message", "") }
                                    .ifBlank { fallback }
                                    .ifBlank {
                                        if (type == "run.cancelled") "Run cancelled" else "Run failed"
                                    }
                                turnResult.completeExceptionally(HermesException(errText))
                            }
                            "tool.start" -> {
                                onStatus("Working…")
                            }
                        }
                        return
                    }

                    // Server->client JSON-RPC request: reply immediately so the agent fails fast.
                    if (frame.has("id") && !frame.has("result") && !frame.has("error")) {
                        val reply = JSONObject()
                            .put("jsonrpc", "2.0")
                            .put("id", frame.get("id"))
                            .put(
                                "error",
                                JSONObject()
                                    .put("code", -32601)
                                    .put("message", "not supported by hermes-voice")
                            )
                        webSocket.send(reply.toString())
                        return
                    }
                }

                if (frame.has("id") && (frame.has("result") || frame.has("error"))) {
                    val idVal = frame.optLong("id", Long.MIN_VALUE)
                    if (idVal != Long.MIN_VALUE) {
                        pendingRpc.remove(idVal)?.complete(frame)
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = response?.let { "HTTP ${it.code}: ${it.message}" } ?: t.message
                failAll(HermesException("WebSocket error: ${detail ?: t.javaClass.simpleName}", t))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (!turnResult.isCompleted) {
                    failAll(HermesException("Connection closed ($code${if (reason.isNotBlank()) ": $reason" else ""})"))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!turnResult.isCompleted) {
                    failAll(HermesException("Connection closed ($code)"))
                }
            }
        }

        val webSocket = wsClient.newWebSocket(wsRequest, listener)

        suspend fun sendRpc(method: String, params: JSONObject, timeoutMs: Long): JSONObject {
            val id = idGen.incrementAndGet()
            val deferred = CompletableDeferred<JSONObject>()
            pendingRpc[id] = deferred
            val frame = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", id)
                .put("method", method)
                .put("params", params)
            if (!webSocket.send(frame.toString())) {
                pendingRpc.remove(id)
                throw HermesException("Failed to send $method")
            }
            return try {
                withTimeout(timeoutMs) { deferred.await() }
            } catch (e: TimeoutCancellationException) {
                pendingRpc.remove(id)
                throw HermesException("Timed out waiting for $method", e)
            }
        }

        try {
            try {
                withTimeout(15_000L) { gatewayReady.await() }
            } catch (e: TimeoutCancellationException) {
                throw HermesException("Gateway did not become ready in time", e)
            }

            // Advertise client capabilities before session calls (FIFO over the WebSocket).
            val capFrame = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", idGen.incrementAndGet())
                .put("method", "client.capabilities")
                .put("params", JSONObject().put("server_requests", true))
            if (!webSocket.send(capFrame.toString())) {
                throw HermesException("Failed to send client.capabilities")
            }

            var activeSessionId = ""
            val savedSessionId = settings.sessionId.trim()
            if (savedSessionId.isNotEmpty()) {
                try {
                    val resumeResp = sendRpc(
                        method = "session.resume",
                        params = JSONObject().put("session_id", savedSessionId),
                        timeoutMs = 15_000L,
                    )
                    val result = resumeResp.optJSONObject("result")
                    if (!hasRpcError(resumeResp) && result?.optString("session_id") == savedSessionId) {
                        activeSessionId = savedSessionId
                    } else {
                        settings.clearSession()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    settings.clearSession()
                }
            }

            if (activeSessionId.isEmpty()) {
                val createParams = JSONObject()
                    .put("source", "tui")
                    .put("request_id", uuid4Hex())
                    .put(
                        "client",
                        JSONObject()
                            .put("name", "hermes-voice")
                            .put("version", "0.1.0")
                    )
                val createResp = sendRpc("session.create", createParams, timeoutMs = 15_000L)
                if (hasRpcError(createResp)) {
                    throw HermesException(extractRpcError(createResp, "Failed to create session"))
                }
                val newSessionId = createResp.optJSONObject("result")?.optString("session_id", "").orEmpty()
                if (newSessionId.isEmpty()) {
                    throw HermesException("Gateway returned no session_id")
                }
                activeSessionId = newSessionId
                settings.sessionId = activeSessionId
            }

            // Turn timeout is 120s from prompt.submit.
            val finalReply = try {
                withTimeout(120_000L) {
                    val submitParams = JSONObject()
                        .put("session_id", activeSessionId)
                        .put("text", promptText)
                        .put("submission_id", uuid4Hex())
                    val submitResp = sendRpc("prompt.submit", submitParams, timeoutMs = 15_000L)
                    if (hasRpcError(submitResp)) {
                        throw HermesException(extractRpcError(submitResp, "Prompt rejected"))
                    }
                    turnResult.await()
                }
            } catch (e: TimeoutCancellationException) {
                throw HermesException("Hermes took too long to answer", e)
            }

            if (finalReply.isBlank()) {
                throw HermesException("Hermes returned an empty reply")
            }
            finalReply
        } finally {
            webSocket.close(1000, "done")
        }
    }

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
        val token = settings.accessToken.trim()
        if (token.isEmpty()) return@withContext
        try {
            val base = settings.normalizedBaseUrl()
            val request = Request.Builder()
                .url("$base/api/auth/me")
                .get()
                .header("Accept", "application/json")
                .header("Authorization", "Bearer $token")
                .build()
            val response = executeRaw(baseHttpClient, request)
            if (!response.isSuccessful) return@withContext
            val json = parseJsonOrNull(response.body) ?: return@withContext
            val primary = json.optNonNullString("email")
                .ifBlank { json.optNonNullString("display_name") }
                .ifBlank { json.optNonNullString("user_id") }
            val provider = json.optNonNullString("provider")
                .ifBlank { settings.tokenProvider.trim() }
            val label = when {
                primary.isNotBlank() && provider.isNotBlank() -> "$primary · $provider"
                primary.isNotBlank() -> primary
                else -> ""
            }
            if (label.isNotBlank()) {
                settings.accountLabel = label
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep previous account label if /api/auth/me fails.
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
        val ok = refreshMutex.withLock {
            if (!isTokenExpiringOrMissing()) {
                true
            } else {
                performRefreshLocked()
            }
        }
        val token = settings.accessToken
        if (!ok || token.isBlank()) {
            settings.clearAuth()
            throw HermesException(SESSION_EXPIRED_MESSAGE)
        }
        return token
    }

    private suspend fun refreshAuthAfter401(failedAccessToken: String): Boolean =
        refreshMutex.withLock {
            // Single-flight: if another coroutine already rotated the token, reuse it instead of
            // sending a second refresh with a rotating refresh token.
            val current = settings.accessToken
            if (current.isNotBlank() && current != failedAccessToken) {
                true
            } else {
                performRefreshLocked()
            }
        }

    private fun performRefreshLocked(): Boolean {
        val refreshToken = settings.refreshToken.trim()
        if (refreshToken.isEmpty()) {
            return false
        }
        val base = settings.normalizedBaseUrl()
        val bodyJson = JSONObject()
            .put("refresh_token", refreshToken)
            .put("provider", settings.tokenProvider)

        val request = Request.Builder()
            .url("$base/auth/native/refresh")
            .post(bodyJson.toString().toRequestBody(jsonMediaType))
            .header("Accept", "application/json")
            .build()

        val response = executeRaw(baseHttpClient, request)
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
            else -> {
                throw HermesException(
                    "Could not reach server: ${extractError(response.code, response.body, "HTTP ${response.code}")}"
                )
            }
        }
    }

    private suspend fun executeAuthenticated(
        client: OkHttpClient,
        buildRequest: (accessToken: String) -> Request,
    ): String {
        val token = ensureFreshAccessToken()
        val firstAttempt = executeRaw(client, buildRequest(token))
        if (firstAttempt.code == 401) {
            val refreshed = refreshAuthAfter401(token)
            val newToken = settings.accessToken
            if (!refreshed || newToken.isBlank()) {
                settings.clearAuth()
                throw HermesException(SESSION_EXPIRED_MESSAGE)
            }
            val retry = executeRaw(client, buildRequest(newToken))
            if (retry.code == 401) {
                settings.clearAuth()
                throw HermesException(SESSION_EXPIRED_MESSAGE)
            }
            if (!retry.isSuccessful) {
                throw HermesException(extractError(retry.code, retry.body, "Request failed"))
            }
            return retry.body
        }
        if (!firstAttempt.isSuccessful) {
            throw HermesException(extractError(firstAttempt.code, firstAttempt.body, "Request failed"))
        }
        return firstAttempt.body
    }

    private data class RawResponse(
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

    private fun parseTokenPayload(json: JSONObject): TokenPayload {
        val accessToken = json.optNonNullString("access_token")
        if (accessToken.isEmpty()) {
            throw HermesException("Server returned no access token")
        }
        return TokenPayload(
            accessToken = accessToken,
            refreshToken = json.optNonNullString("refresh_token"),
            tokenType = json.optNonNullString("token_type").ifEmpty { "Bearer" },
            expiresAt = if (json.has("expires_at") && !json.isNull("expires_at")) {
                json.optLong("expires_at", 0L)
            } else {
                0L
            },
            provider = json.optNonNullString("provider"),
            userId = json.optNonNullString("user_id"),
        )
    }

    private fun JSONObject.optNonNullString(key: String): String {
        if (!has(key) || isNull(key)) return ""
        return optString(key, "").trim()
    }

    private fun hasRpcError(frame: JSONObject): Boolean =
        frame.has("error") && !frame.isNull("error")

    private fun extractRpcError(frame: JSONObject, fallback: String): String {
        val err = frame.optJSONObject("error") ?: return fallback
        val msg = err.optNonNullString("message")
        val code = err.optInt("code", 0)
        return when {
            msg.isNotEmpty() -> msg
            code != 0 -> "$fallback (code $code)"
            else -> fallback
        }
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

    private fun parseJsonOrNull(text: String): JSONObject? {
        if (text.isBlank()) return null
        return try {
            JSONObject(text)
        } catch (_: Exception) {
            null
        }
    }

    private fun uuid4Hex(): String = UUID.randomUUID().toString().replace("-", "")

    companion object {
        const val SESSION_EXPIRED_MESSAGE = "Session expired — open Settings and tap Connect"
        private const val EXPIRY_LEEWAY_SECONDS = 120L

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
            val ext = when (mime) {
                "audio/mpeg", "audio/mp3" -> "mp3"
                "audio/wav", "audio/x-wav", "audio/wave" -> "wav"
                "audio/ogg", "audio/opus" -> "ogg"
                "audio/webm" -> "webm"
                "audio/aac", "audio/mp4" -> "m4a"
                else -> "mp3"
            }
            return TtsAudio(bytes = bytes, extension = ext)
        }
    }
}
