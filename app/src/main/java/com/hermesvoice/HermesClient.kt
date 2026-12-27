package com.hermesvoice

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.WebSocket
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.coroutines.CoroutineContext

/**
 * [mayHaveRun] marks a failure after the prompt may have reached the gateway: the turn may be running
 * or have run there, so the same prompt must not be sent again without the user asking.
 */
open class HermesException(
    message: String,
    cause: Throwable? = null,
    val mayHaveRun: Boolean = false,
) : Exception(message, cause)

data class TtsAudio(
    val bytes: ByteArray,
    val extension: String,
)

/**
 * Talks to the Hermes server: native sign-in token exchange/refresh, the audio REST endpoints and
 * one prompt turn per call over the gateway JSON-RPC WebSocket.
 */
class HermesClient internal constructor(
    private val settings: SettingsStore,
    webSockets: WebSocket.Factory,
) {
    constructor(settings: SettingsStore) : this(settings, HermesHttp.webSocket)

    private val httpClient = HermesHttp.api
    private val gatewayTurns = GatewayTurnRunner(webSockets, settings)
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
            val saved = settings.saveTokensForNewSignIn(tokens) { stored ->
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

    /** The agents (Hermes profiles) of the server. */
    internal suspend fun listProfiles(): List<AgentProfile> = withContext(Dispatchers.IO) {
        val body = executeAuthenticated(httpClient) { base, accessToken ->
            jsonRequest("$base/api/profiles", accessToken = accessToken)
        }
        parseAgentProfiles(body)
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

    /**
     * Sends a 16 kHz mono WAV clip to the gateway's `songid` plugin (Shazam on the host) and parses
     * its answer. A 404 means the plugin is not mounted on that server.
     */
    suspend fun identifySong(wavBytes: ByteArray): SongIdResult = withContext(Dispatchers.IO) {
        val b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP)
        val payload = JSONObject()
            .put("data_url", "data:audio/wav;base64,$b64")
            .put("mime_type", "audio/wav")
            .toString()
        val body = executeAuthenticated(
            HermesHttp.audio,
            notFoundMessage = SONG_ID_UNAVAILABLE_MESSAGE,
            failureMessage = "Song recognition failed",
        ) { base, accessToken ->
            jsonRequest("$base$SONG_ID_PATH", payload, accessToken)
        }
        parseSongIdBody(body)
    }

    /**
     * Fetches a one-time WebSocket ticket and returns a [SpeakStream] for `/api/audio/speak-stream`,
     * or null when ticket/auth fails so the caller can fall back to `POST /api/audio/speak`.
     */
    internal suspend fun openSpeakStream(context: Context): SpeakStream? = withContext(Dispatchers.IO) {
        try {
            val (_, wsUrl) = fetchTicketedWsUrl(SPEAK_STREAM_WS_PATH)
            SpeakStream(url = wsUrl, context = context.applicationContext ?: context)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Opens the gateway's live transcription stream for this voice turn, or null when ticket/auth
     * fails so the caller can fall back to uploading the recorded clip.
     */
    internal suspend fun openTranscribeStream(): TranscribeStream? = withContext(Dispatchers.IO) {
        try {
            val (_, wsUrl) = fetchTicketedWsUrl(TRANSCRIBE_STREAM_WS_PATH + "?purpose=conversation")
            TranscribeStream(url = wsUrl, webSockets = HermesHttp.webSocket).also {
                if (!it.start()) return@withContext null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    /** The server base URL and a ticketed WebSocket URL for [path] from the same server. */
    private suspend fun fetchTicketedWsUrl(path: String = GATEWAY_WS_PATH): Pair<String, String> {
        var httpBase = ""
        var wsBase = ""
        val body = executeAuthenticated(httpClient) { base, accessToken ->
            httpBase = base
            wsBase = ServerUrl.toWebSocketBaseUrl(base)
            jsonRequest("$base/api/auth/ws-ticket", "{}", accessToken)
        }
        val json = parseJsonOrNull(body)
            ?: throw HermesException("Invalid response from ws-ticket")
        val ticket = json.optNonNullString("ticket")
        if (ticket.isEmpty()) {
            throw HermesException("Missing WebSocket ticket")
        }
        return httpBase to ticketedWsUrl(wsBase, path, ticket)
    }

    // ---- Agent turn over the gateway WebSocket ---------------------------------------------

    /**
     * Refreshes an expiring access token while listening and makes one small request, so that DNS,
     * TCP and TLS are done and a pooled connection is ready. Only the refresh can fail.
     */
    suspend fun warmConnection() {
        withContext(Dispatchers.IO) {
            val auth = session.fresh()
            try {
                // Bounded: the turn's own preparation waits for this.
                withTimeoutOrNull(WARM_REQUEST_TIMEOUT_MS) {
                    val base = ServerUrl.requireSecureUrl(auth.baseUrl)
                    httpClient.newCall(
                        jsonRequest("$base/api/audio/voice-config", accessToken = auth.accessToken),
                    ).awaitRaw()
                }
            } catch (e: Exception) {
                rethrowIfCancelled(e)
            }
        }
    }

    /**
     * Prepares a gateway socket while the user is speaking: fetches a ws-ticket, opens the socket,
     * awaits `gateway.ready`, sends `client.capabilities`, and resumes any saved session. Never
     * creates a new session. Closes/cancels anything opened and throws on failure.
     */
    internal suspend fun prepareTurn(): PreparedTurn = prepareOrCancel(Dispatchers.IO) {
        val generation = settings.authGeneration()
        val (baseUrl, wsUrl) = fetchTicketedWsUrl()
        val wsRequest = Request.Builder().url(wsUrl).build()
        // Read last: fetching the ticket takes a moment, in which the user may switch agents.
        gatewayTurns.prepare(wsRequest, baseUrl, generation, settings.agentProfile.trim())
    }

    /**
     * Sends [promptText] to the chosen agent, in the saved (or a new) gateway session, and returns
     * the final reply.
     * [onDelta] receives the accumulated streamed text so far; [onStatus] short status hints.
     * [voiceTurn] tells the server the prompt was spoken; [onConnected] is called right before it is sent.
     * When [prepared] is provided and still valid for the current auth/session/agent, it is reused;
     * otherwise it is closed and a fresh connection is opened. Ownership of [prepared] passes here.
     * [onSessionSaved] is called for each change the turn itself makes to the saved session id.
     */
    internal suspend fun runTurn(
        promptText: String,
        onDelta: (String) -> Unit = {},
        onStatus: (String) -> Unit = {},
        voiceTurn: Boolean = false,
        onConnected: () -> Unit = {},
        prepared: PreparedTurn? = null,
        onSessionSaved: () -> Unit = {},
    ): String {
        try {
            return withContext(Dispatchers.IO) {
                val usablePrepared = prepared?.takeIf { isPreparedForCurrentAuth(it) }
                if (prepared != null && usablePrepared == null) {
                    prepared.close()
                }
                gatewayTurns.run(
                    requestProvider = { Request.Builder().url(fetchTicketedWsUrl().second).build() },
                    promptText = promptText,
                    onDelta = onDelta,
                    onStatus = onStatus,
                    voiceTurn = voiceTurn,
                    onConnected = onConnected,
                    prepared = usablePrepared,
                    onSessionSaved = onSessionSaved,
                    profile = settings.agentProfile.trim(),
                )
            }
        } finally {
            // If cancelled before entering withContext(Dispatchers.IO), ownership never reached the runner.
            prepared?.close()
        }
    }

    private fun isPreparedForCurrentAuth(prepared: PreparedTurn): Boolean =
        isPreparedAuthValid(
            preparedBaseUrl = prepared.baseUrl,
            preparedGeneration = prepared.authGeneration,
            currentAuth = settings.auth(),
            currentGeneration = settings.authGeneration(),
        )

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
     * A 404 with [notFoundMessage] set (a route this server does not have) throws that message.
     */
    private suspend fun executeAuthenticated(
        client: OkHttpClient,
        notFoundMessage: String? = null,
        failureMessage: String = "Request failed",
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
            if (response.code == 404 && notFoundMessage != null) {
                throw HermesException(notFoundMessage)
            }
            throw HermesException(extractError(response.code, response.body, failureMessage))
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

        /** A chosen agent (profile) that the server cannot switch to: the turn is not sent elsewhere. */
        const val SWITCH_AGENTS_MESSAGE = "This server can't switch agents — update Hermes or choose Server default"

        /** Shown when signed in but the server did not provide an account name. */
        const val DEFAULT_CONNECTION_LABEL = "Connected"

        /** The gateway `songid` plugin's identify route (mounted under `/api/plugins/songid/`). */
        const val SONG_ID_PATH = "/api/plugins/songid/identify"

        /** A 404 from [SONG_ID_PATH]: the plugin is not enabled on that server. */
        const val SONG_ID_UNAVAILABLE_MESSAGE = "Song recognition isn't set up on this server"

        internal const val GATEWAY_WS_PATH = "/api/ws"
        internal const val SPEAK_STREAM_WS_PATH = "/api/audio/speak-stream"
        internal const val TRANSCRIBE_STREAM_WS_PATH = "/api/audio/transcribe-stream"

        private const val WARM_REQUEST_TIMEOUT_MS = 2_000L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun ticketedWsUrl(wsBase: String, path: String, ticket: String): String {
            val separator = if ("?" in path) "&" else "?"
            return "$wsBase$path${separator}ticket=${URLEncoder.encode(ticket, "UTF-8")}"
        }

        internal fun isPreparedAuthValid(
            preparedBaseUrl: String?,
            preparedGeneration: Long?,
            currentAuth: AuthSnapshot,
            currentGeneration: Long,
        ): Boolean {
            if (preparedGeneration != null && preparedGeneration != currentGeneration) return false
            val expectedBase = preparedBaseUrl ?: return true
            if (currentAuth.accessToken.isBlank() && currentAuth.refreshToken.isBlank()) return false
            val currentBase = try {
                ServerUrl.requireSecureUrl(currentAuth.baseUrl)
            } catch (_: Exception) {
                return false
            }
            return currentBase == expectedBase
        }

        internal fun extractError(code: Int, body: String, fallback: String): String {
            val json = parseJsonOrNull(body)
            val detail = json?.optStringValue("detail").orEmpty()
                .ifEmpty { json?.optStringValue("error").orEmpty() }
                .ifEmpty { json?.optStringValue("message").orEmpty() }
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

/**
 * Runs [prepare] in [context]. `withContext` throws its result away when the caller is cancelled at
 * the end, so a turn prepared by then is dropped here instead of leaking its socket.
 */
internal suspend fun prepareOrCancel(
    context: CoroutineContext,
    prepare: suspend () -> PreparedTurn,
): PreparedTurn {
    var prepared: PreparedTurn? = null
    try {
        return withContext(context) {
            prepare().also {
                prepared = it
                currentCoroutineContext().ensureActive()
            }
        }
    } catch (e: Throwable) {
        prepared?.cancel()
        throw e
    }
}

/**
 * Owns a best-effort gateway preparation launched while the user is speaking. Preparation errors
 * are swallowed so the turn falls back to connecting at submit. Either [awaitAndTake] transfers the
 * [PreparedTurn] to [HermesClient.runTurn], or [close] cancels preparation and closes any unused socket.
 */
internal class TurnPreparation(
    scope: CoroutineScope,
    warm: suspend () -> Unit,
    prepare: suspend () -> PreparedTurn,
) {
    constructor(scope: CoroutineScope, client: HermesClient) : this(
        scope = scope,
        warm = client::warmConnection,
        prepare = client::prepareTurn,
    )

    private val lock = Any()
    private var prepared: PreparedTurn? = null
    private var closed = false

    private val job: Job = scope.launch(Dispatchers.IO) {
        val result = try {
            warm()
            prepare()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (result == null) return@launch
        val discard = synchronized(lock) {
            if (closed) {
                true
            } else {
                prepared = result
                false
            }
        }
        if (discard) result.close()
    }

    /**
     * Waits for in-flight preparation (if any) and transfers ownership of the prepared turn. One
     * that takes longer than [timeoutMs] is given up, so the turn connects afresh.
     */
    suspend fun awaitAndTake(timeoutMs: Long = 3_000L): PreparedTurn? {
        val finished = try {
            withTimeoutOrNull(timeoutMs) {
                job.join()
                true
            }
        } catch (e: CancellationException) {
            close()
            throw e
        }
        if (finished == null) {
            close()
            return null
        }
        return synchronized(lock) {
            val current = prepared
            prepared = null
            current
        }
    }

    /** Cancels in-flight preparation and gracefully closes any unused prepared socket. */
    fun close() {
        val toClose = synchronized(lock) {
            closed = true
            val current = prepared
            prepared = null
            current
        }
        job.cancel()
        toClose?.close()
    }
}
