package com.hermesvoice

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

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
    private val httpClient = HermesHttp.api
    private val gatewayTurns = GatewayTurnRunner(HermesHttp.webSocket, settings)
    private val session = AuthSession(settings, sendRefresh = ::sendRefresh)

    // ---- Sign-in ---------------------------------------------------------------------------

    /**
     * One-time exchange of the loopback authorization [code] for tokens (PKCE [codeVerifier]) at
     * [baseUrl], the server the sign-in was started with.
     */
    suspend fun exchangeNativeCode(baseUrl: String, code: String, codeVerifier: String) {
        withContext(Dispatchers.IO) {
            val body = JSONObject()
                .put("code", code)
                .put("code_verifier", codeVerifier)
            val response = httpClient.newCall(
                jsonRequest("$baseUrl/auth/native/token", body = body.toString()),
            ).awaitRaw()
            if (!response.isSuccessful) {
                throw HermesException(extractError(response.code, response.body, "Sign-in failed"))
            }
            val json = parseJsonOrNull(response.body)
                ?: throw HermesException("Invalid response from token exchange")
            val tokens = AuthSession.tokensFrom(json, previous = AuthSnapshot(baseUrl = baseUrl))
                ?: throw HermesException("Server returned no access token")
            val job = currentCoroutineContext().job
            val saved = settings.saveTokens(tokens) { stored ->
                // Disconnect cancels this job before it signs out, so checking here (under the
                // store's lock) means a cancelled sign-in can never come back after it.
                job.ensureActive()
                stored.baseUrl == baseUrl
            }
            if (!saved) throw HermesException(AuthSession.SERVER_CHANGED_MESSAGE)
            fetchAccountLabel(tokens)
        }
    }

    fun connectionSummary(): String =
        settings.accountLabel.trim().ifBlank { DEFAULT_CONNECTION_LABEL }

    suspend fun testConnection(): String {
        checkVoiceConfig()
        if (settings.accountLabel.isBlank()) {
            fetchAccountLabel(settings.auth())
        }
        return connectionSummary()
    }

    // ---- REST endpoints --------------------------------------------------------------------

    suspend fun checkVoiceConfig(): JSONObject = withContext(Dispatchers.IO) {
        val body = executeAuthenticated(httpClient) { base, accessToken ->
            jsonRequest("$base/api/audio/voice-config", accessToken = accessToken)
        }
        parseOkResponse(body, "Invalid response from voice-config", "Voice config unavailable")
    }

    suspend fun transcribe(wavBytes: ByteArray): String = withContext(Dispatchers.IO) {
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val payload = JSONObject()
            .put("data_url", "data:audio/wav;base64,$b64")
            .put("mime_type", "audio/wav")
            .toString()
        val body = executeAuthenticated(HermesHttp.audio) { base, accessToken ->
            jsonRequest("$base/api/audio/transcribe", payload, accessToken)
        }
        parseOkResponse(body, "Invalid STT response", "Transcription failed")
            .optNonNullString("transcript")
    }

    suspend fun speak(text: String): TtsAudio = withContext(Dispatchers.IO) {
        val payload = JSONObject().put("text", text).toString()
        val body = executeAuthenticated(HermesHttp.audio) { base, accessToken ->
            jsonRequest("$base/api/audio/speak", payload, accessToken)
        }
        val json = parseOkResponse(body, "Invalid TTS response", "Speech synthesis failed")
        decodeDataUrl(json.optNonNullString("data_url"))
    }

    /** The gateway URL with a one-time ticket, both from the same server. */
    private suspend fun fetchTicketedWsUrl(): String {
        var wsBase = ""
        val body = executeAuthenticated(httpClient) { base, accessToken ->
            wsBase = ServerUrl.toWebSocketBaseUrl(base)
            jsonRequest("$base/api/auth/ws-ticket", "{}", accessToken)
        }
        val json = parseJsonOrNull(body)
            ?: throw HermesException("Invalid response from ws-ticket")
        val ticket = json.optNonNullString("ticket")
        if (ticket.isEmpty()) {
            throw HermesException("Missing WebSocket ticket")
        }
        return "$wsBase/api/ws?ticket=${URLEncoder.encode(ticket, "UTF-8")}"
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
        val wsRequest = Request.Builder().url(fetchTicketedWsUrl()).build()
        gatewayTurns.run(wsRequest, promptText, onDelta, onStatus)
    }

    // ---- Tokens ----------------------------------------------------------------------------

    private suspend fun sendRefresh(auth: AuthSnapshot): RawResponse {
        val body = JSONObject()
            .put("refresh_token", auth.refreshToken.trim())
            .put("provider", auth.provider)
        return httpClient.newCall(
            jsonRequest("${ServerUrl.requireSecureUrl(auth.baseUrl)}/auth/native/refresh", body = body.toString()),
        ).awaitRaw()
    }

    private suspend fun fetchAccountLabel(auth: AuthSnapshot) = withContext(Dispatchers.IO) {
        val accessToken = auth.accessToken.trim()
        if (accessToken.isEmpty()) return@withContext
        try {
            val response = httpClient.newCall(
                jsonRequest("${ServerUrl.requireSecureUrl(auth.baseUrl)}/api/auth/me", accessToken = accessToken),
            ).awaitRaw()
            if (!response.isSuccessful) return@withContext
            val json = parseJsonOrNull(response.body) ?: return@withContext
            val primary = json.optNonNullString("email")
                .ifBlank { json.optNonNullString("display_name") }
                .ifBlank { json.optNonNullString("user_id") }
            val provider = json.optNonNullString("provider")
                .ifBlank { auth.provider.trim() }
            val label = formatAccountLabel(primary, provider)
            if (label.isNotBlank()) {
                settings.saveAccountLabel(label) { it.sameLoginAs(auth) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the previous account label if /api/auth/me fails.
        }
    }

    // ---- HTTP plumbing ---------------------------------------------------------------------

    /**
     * Runs an authenticated request, refreshing once (single-flight) and retrying on HTTP 401.
     * [buildRequest] gets the server and the access token of one sign-in, so a token never travels
     * to a server that did not issue it. Returns the response body of a successful response.
     */
    private suspend fun executeAuthenticated(
        client: OkHttpClient,
        buildRequest: (base: String, accessToken: String) -> Request,
    ): String {
        suspend fun send(auth: AuthSnapshot): RawResponse =
            client.newCall(buildRequest(ServerUrl.requireSecureUrl(auth.baseUrl), auth.accessToken)).awaitRaw()

        val auth = session.fresh()
        var response = send(auth)
        if (response.code == 401) {
            val renewed = session.afterUnauthorized(auth)
            response = send(renewed)
            if (response.code == 401) {
                session.expire(renewed)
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

    companion object {
        const val SESSION_EXPIRED_MESSAGE = "Session expired — open Settings and tap Connect"

        /** Shown when signed in but the server did not provide an account name. */
        const val DEFAULT_CONNECTION_LABEL = "Connected"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun extractError(code: Int, body: String, fallback: String): String {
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
