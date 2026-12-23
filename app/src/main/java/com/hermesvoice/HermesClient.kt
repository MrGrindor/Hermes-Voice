package com.hermesvoice

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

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

    /**
     * Refreshes outlive the caller: a cancelled caller stops waiting at once, but the rotated
     * refresh token in the response must still be stored or the user is signed out.
     */
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

    private val gatewayTurns = GatewayTurnRunner(wsClient, settings)

    // ---- Sign-in ---------------------------------------------------------------------------

    /** One-time exchange of the loopback authorization [code] for tokens (PKCE [codeVerifier]). */
    suspend fun exchangeNativeCode(code: String, codeVerifier: String) {
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("code", code)
                .put("code_verifier", codeVerifier)
            val response = httpClient.newCall(
                jsonRequest("${settings.normalizedBaseUrl()}/auth/native/token", body = body.toString()),
            ).awaitRaw()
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

        gatewayTurns.run(wsRequest, promptText, onDelta, onStatus)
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
            val response = httpClient.newCall(
                jsonRequest("${settings.normalizedBaseUrl()}/api/auth/me", accessToken = accessToken),
            ).awaitRaw()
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
        val refreshed = refreshLocked {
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
        refreshLocked {
            // Single-flight: if another coroutine already rotated the token, reuse it instead of
            // sending a second refresh with a rotating refresh token.
            val current = settings.accessToken
            (current.isNotBlank() && current != failedAccessToken) || performRefreshLocked()
        }

    private suspend fun refreshLocked(refresh: suspend () -> Boolean): Boolean {
        currentCoroutineContext().ensureActive()
        return refreshScope.async { refreshMutex.withLock { refresh() } }.await()
    }

    /** Must be called with [refreshMutex] held. */
    private suspend fun performRefreshLocked(): Boolean {
        val refreshToken = settings.refreshToken.trim()
        if (refreshToken.isEmpty()) {
            return false
        }
        val body = JSONObject()
            .put("refresh_token", refreshToken)
            .put("provider", settings.tokenProvider)
        val response = httpClient.newCall(
            jsonRequest("${settings.normalizedBaseUrl()}/auth/native/refresh", body = body.toString()),
        ).awaitRaw()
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
        var response = client.newCall(buildRequest(accessToken)).awaitRaw()
        if (response.code == 401) {
            val refreshed = refreshAuthAfter401(accessToken)
            val newAccessToken = settings.accessToken
            if (!refreshed || newAccessToken.isBlank()) {
                expireSession()
            }
            response = client.newCall(buildRequest(newAccessToken)).awaitRaw()
            if (response.code == 401) {
                expireSession()
            }
        }
        if (!response.isSuccessful) {
            throw HermesException(extractError(response.code, response.body, "Request failed"))
        }
        return response.body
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
