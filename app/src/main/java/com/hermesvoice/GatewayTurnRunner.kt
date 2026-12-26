package com.hermesvoice

import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Where the gateway session of the ongoing conversation is remembered. */
internal interface SessionIdStore {
    var sessionId: String
    fun clearSession()
    fun compareAndSetSession(expected: String, newValue: String): Boolean

    /** Grows with every [clearSession] and every id changed by [compareAndSetSession]. */
    fun sessionGeneration(): Long
}

/**
 * The saved session as one turn (or its preparation) sees it. Ids are only saved while nothing but
 * the turn itself has changed the session, so a conversation cleared meanwhile stays cleared.
 */
private class TurnSession(private val store: SessionIdStore, private val onSaved: () -> Unit) {
    private var generation = store.sessionGeneration()

    val savedId: String get() = store.sessionId.trim()
    val isUnchanged: Boolean get() = store.sessionGeneration() == generation

    /** Replaces [expected] by the different id [newId]. Returns false when the user was faster. */
    fun replace(expected: String, newId: String): Boolean {
        if (!store.compareAndSetSession(expected, newId)) return false
        generation++
        onSaved()
        return isUnchanged
    }
}

internal class GatewayTimeouts(
    val readyMs: Long = 15_000L,
    val rpcMs: Long = 15_000L,
    /** Overall cap for one turn from `prompt.submit`; the idle timeout below usually fires first. */
    val turnMs: Long = 600_000L,
    /** No event of our turn for this long fails it, even while it is still streaming or tool-calling. */
    val turnIdleMs: Long = 60_000L,
    /** Bounds each step of stopping an abandoned turn, which the caller has to wait for. */
    val stopMs: Long = 2_000L,
    /** How long a prepared socket may take to show that it is still alive. */
    val pingMs: Long = 2_000L,
)

/**
 * A gateway WebSocket prepared ahead of `prompt.submit` (connected, `gateway.ready` received,
 * `client.capabilities` sent, and any saved session resumed). Never creates a new session.
 */
internal class PreparedTurn internal constructor(
    internal val connection: GatewayConnection,
    val sessionId: String?,
    val sessionCreated: Boolean = false,
    internal val baseUrl: String? = null,
    internal val authGeneration: Long? = null,
    /** The Hermes profile it was prepared for; "" is the server's own. */
    val profile: String = "",
) {
    val isUsable: Boolean get() = connection.isUsable

    internal fun claim(turn: GatewayTurn): Boolean = connection.attachTurn(turn)

    /** Graceful close (1000) for an unused prepared socket. Safe to call repeatedly from any thread. */
    fun close() {
        connection.close()
    }

    /** Immediate drop (`socket.cancel()`). Safe to call repeatedly from any thread. */
    fun cancel() {
        connection.cancel()
    }
}

/**
 * Runs one prompt turn per call, each over its own gateway WebSocket. Only this class's own timeouts
 * become a [HermesException]; a timeout or cancellation of the caller passes through unchanged.
 * Once `prompt.submit` was sent, every failure is marked [HermesException.mayHaveRun], unless the
 * gateway answered the submit itself with an error.
 */
internal class GatewayTurnRunner(
    private val webSockets: WebSocket.Factory,
    private val sessions: SessionIdStore,
    private val timeouts: GatewayTimeouts = GatewayTimeouts(),
) {
    /** Cleared when this gateway turns out to be too old to know the field. */
    @Volatile private var sendVoiceTurn = true
    @Volatile private var sendOmitMessages = true

    /**
     * Opens a gateway socket, awaits `gateway.ready`, sends `client.capabilities`, and resumes any
     * saved session. Does not create a new session when none is saved (that waits until submit).
     * Cancels the socket and rethrows on any failure. A non-blank [profile] names the Hermes profile
     * the turn is for.
     */
    suspend fun prepare(
        request: Request,
        baseUrl: String? = null,
        authGeneration: Long? = null,
        profile: String = "",
    ): PreparedTurn {
        val gateway = GatewayConnection()
        try {
            gateway.open(webSockets, request)
            val resumedId = setupConnection(gateway, TurnSession(sessions, onSaved = {}), profile)
            return PreparedTurn(
                connection = gateway,
                sessionId = resumedId,
                sessionCreated = false,
                baseUrl = baseUrl,
                authGeneration = authGeneration,
                profile = profile,
            )
        } catch (e: Throwable) {
            gateway.cancel()
            throw e
        }
    }

    /**
     * [onDelta] receives the reply streamed so far, at a bounded rate; [onStatus] status hints.
     * [voiceTurn] marks a spoken prompt; [onConnected] is called once the session is ready for it.
     * If [prepared] is usable and still matches the saved session and [profile], it is reused;
     * otherwise it is closed and a fresh connection is opened. Ownership of [prepared] always passes
     * to this call.
     * [onSessionSaved] is called for each change this turn itself makes to the saved session id.
     * A non-blank [profile] names the Hermes profile that answers.
     */
    suspend fun run(
        request: Request,
        promptText: String,
        onDelta: (String) -> Unit,
        onStatus: (String) -> Unit,
        voiceTurn: Boolean = false,
        onConnected: () -> Unit = {},
        prepared: PreparedTurn? = null,
        onSessionSaved: () -> Unit = {},
        profile: String = "",
    ): String = run(
        requestProvider = { request },
        promptText = promptText,
        onDelta = onDelta,
        onStatus = onStatus,
        voiceTurn = voiceTurn,
        onConnected = onConnected,
        prepared = prepared,
        onSessionSaved = onSessionSaved,
        profile = profile,
    )

    suspend fun run(
        requestProvider: suspend () -> Request,
        promptText: String,
        onDelta: (String) -> Unit,
        onStatus: (String) -> Unit,
        voiceTurn: Boolean = false,
        onConnected: () -> Unit = {},
        prepared: PreparedTurn? = null,
        onSessionSaved: () -> Unit = {},
        profile: String = "",
    ): String {
        var adopted: PreparedTurn? = null
        try {
            return coroutineScope {
                // Events keep arriving while a cancelled turn is being stopped; its caller has moved on.
                val job = currentCoroutineContext().job
                val showDelta: (String) -> Unit = { if (job.isActive) onDelta(it) }
                val streamedText = StreamedText()
                val turn = GatewayTurn(
                    streamedText = streamedText,
                    onStatus = { if (job.isActive) onStatus(it) },
                )

                val session = TurnSession(sessions, onSessionSaved)
                // The session is compared again after the ping, which takes a moment.
                val candidate = prepared?.takeIf { canReuse(it, profile) && isAlive(it) && canReuse(it, profile) }
                val gateway: GatewayConnection
                val resumedSessionId: String?
                val reusedPrepared: Boolean
                if (candidate != null && candidate.claim(turn)) {
                    adopted = candidate
                    gateway = candidate.connection
                    resumedSessionId = candidate.sessionId
                    reusedPrepared = true
                } else {
                    prepared?.close()
                    gateway = GatewayConnection().also { it.attachTurn(turn) }
                    gateway.open(webSockets, requestProvider())
                    resumedSessionId = null
                    reusedPrepared = false
                }

                val deltas = launch { streamedText.showWhileStreaming(showDelta) }
                var submission: Deferred<JSONObject>? = null
                var completed = false
                var mayHaveRun = false
                try {
                    val sessionId = if (reusedPrepared) {
                        resumedSessionId ?: createSession(gateway, session, profile)
                    } else {
                        setupConnection(gateway, session, profile) ?: createSession(gateway, session, profile)
                    }
                    onConnected()
                    // The turn timeout starts at submit.
                    val reply = withTimeoutOrNull(timeouts.turnMs) {
                        suspend fun submit(markVoice: Boolean): JSONObject {
                            turn.submitting(sessionId)
                            val params = submitParams(sessionId, promptText, markVoice, profile)
                            val response = gateway.request("prompt.submit", params)
                            submission = response
                            mayHaveRun = true
                            return gateway.await(response, "prompt.submit", timeouts.rpcMs)
                                .also { mayHaveRun = !hasRpcError(it) }
                        }

                        val markVoice = voiceTurn && sendVoiceTurn
                        var response = submit(markVoice)
                        if (markVoice && isInvalidParams(response)) {
                            response = submit(markVoice = false)
                            // Refused either way: then the field was not what the gateway objected to.
                            if (!isInvalidParams(response)) sendVoiceTurn = false
                        }
                        acceptSubmission(turn, response, profile)
                        awaitReplyWithinIdleTimeout(turn)
                    } ?: throw HermesException("Hermes took too long to answer")
                    completed = true
                    if (reply.isBlank()) {
                        throw HermesException("Hermes returned an empty reply")
                    }
                    reply
                } catch (e: HermesException) {
                    throw if (mayHaveRun) HermesException(e.message.orEmpty(), e, mayHaveRun = true) else e
                } finally {
                    withContext(NonCancellable) { deltas.cancelAndJoin() }
                    streamedText.showNew(showDelta)
                    if (completed) {
                        gateway.close()
                    } else {
                        // Without this the abandoned turn keeps running (and acting) on the server.
                        withContext(NonCancellable) {
                            submission?.let { stopTurn(gateway, turn, it, profile) }
                        }
                        gateway.cancel()
                    }
                }
            }
        } finally {
            if (prepared != null && prepared !== adopted) {
                prepared.close()
            }
        }
    }

    /**
     * Waits for the turn's reply while it keeps making progress: every event of our turn restarts
     * the [GatewayTimeouts.turnIdleMs] wait, and silence for that long fails the turn with the usual
     * message. The overall [GatewayTimeouts.turnMs] cap stays with the caller's timeout.
     */
    private suspend fun awaitReplyWithinIdleTimeout(turn: GatewayTurn): String {
        while (true) {
            val wait = withTimeoutOrNull(timeouts.turnIdleMs) { turn.awaitReplyOrActivity() }
                ?: throw HermesException("Hermes took too long to answer")
            if (wait is TurnWait.ReplyReady) return turn.awaitReply()
        }
    }

    private fun canReuse(prepared: PreparedTurn, profile: String): Boolean =
        prepared.isUsable &&
            prepared.profile == profile &&
            sessions.sessionId.trim() == prepared.sessionId.orEmpty()

    /**
     * One round trip on a prepared socket: after a network change it can look open but be dead. It
     * happens before the submit, which cannot safely be repeated. Drops the socket on failure.
     */
    private suspend fun isAlive(prepared: PreparedTurn): Boolean = try {
        // Any answer will do, also an error from a gateway that does not know the method.
        prepared.connection.call("gateway.ping", JSONObject(), timeouts.pingMs)
        true
    } catch (_: HermesException) {
        prepared.cancel()
        false
    }

    private suspend fun setupConnection(
        gateway: GatewayConnection,
        session: TurnSession,
        profile: String,
    ): String? {
        gateway.awaitReady(timeouts.readyMs)
        // Advertise client capabilities before session calls (FIFO over the WebSocket).
        gateway.request("client.capabilities", JSONObject().put("server_requests", true))
        return resumeSavedSession(gateway, session, profile)
    }

    /** Best effort: stops our submitted turn on the server unless it has already ended. */
    private suspend fun stopTurn(
        gateway: GatewayConnection,
        turn: GatewayTurn,
        submission: Deferred<JSONObject>,
        profile: String,
    ) {
        try {
            if (!turn.isFinished && !turn.isAdmitted) {
                // Cancelled between submit and its response, which names the turn to stop.
                val response = withTimeoutOrNull(timeouts.stopMs) { submission.await() } ?: return
                acceptSubmission(turn, response, profile)
            }
            if (turn.isFinished) return
            val stop = turn.stopRequest(profile) ?: return
            withTimeoutOrNull(timeouts.stopMs) { gateway.request(stop.method, stop.params).await() }
        } catch (_: Exception) {
            // The connection is gone or the prompt was refused: nothing more can be done from here.
        }
    }

    private fun acceptSubmission(turn: GatewayTurn, response: JSONObject, profile: String) {
        if (hasRpcError(response)) {
            throw HermesException(extractTurnError(response, profile, "Prompt rejected"))
        }
        turn.admitted(response.optJSONObject("result") ?: JSONObject())
    }

    /**
     * Resumes the saved conversation and returns its session id, which the gateway may have changed
     * (e.g. to the owner of a compressed session). Forgets it only when the gateway answers that it
     * does not know it; any other error and a lost or slow connection fail the turn and keep it.
     * Null when there is nothing to resume, also because the conversation was cleared or changed
     * meanwhile; what is saved then is not this turn's to touch. Also null when the gateway refuses
     * every attempt that names [profile]: creating a session then reports that.
     */
    private suspend fun resumeSavedSession(
        gateway: GatewayConnection,
        session: TurnSession,
        profile: String,
    ): String? {
        if (!session.isUnchanged) return null
        val savedSessionId = session.savedId
        if (savedSessionId.isEmpty()) return null
        suspend fun resume(omitMessages: Boolean): JSONObject {
            val params = JSONObject().put("session_id", savedSessionId).putProfile(profile)
            // Only the id is used; a long conversation's transcript would just slow the turn down.
            if (omitMessages) params.put("omit_messages", true)
            return gateway.call("session.resume", params, timeouts.rpcMs)
        }

        val omitMessages = sendOmitMessages
        var response = resume(omitMessages)
        if (omitMessages && isInvalidParams(response)) {
            response = resume(omitMessages = false)
            if (!isInvalidParams(response)) sendOmitMessages = false
        }
        // Never resumed without the profile: that would silently ask another agent.
        if (profile.isNotBlank() && isInvalidParams(response)) {
            // Forgotten, so the session created for this turn can be saved instead of being refused.
            if (session.isUnchanged) session.replace(savedSessionId, "")
            return null
        }
        if (hasRpcError(response) && !isSessionNotFound(response)) {
            throw HermesException(extractTurnError(response, profile, "Failed to resume session"))
        }
        val resumedId = response.optJSONObject("result")?.optNonNullString("session_id").orEmpty()
        if (resumedId.isEmpty()) {
            if (session.isUnchanged) session.replace(savedSessionId, "")
            return null
        }
        val stillCurrent = if (resumedId != savedSessionId) {
            session.isUnchanged && session.replace(savedSessionId, resumedId)
        } else {
            session.isUnchanged && session.savedId == savedSessionId
        }
        return resumedId.takeIf { stillCurrent }
    }

    /** The new session is used for this turn either way, but only saved if the user did not start over. */
    private suspend fun createSession(gateway: GatewayConnection, session: TurnSession, profile: String): String {
        val params = JSONObject()
            .put("source", "tui")
            .put("request_id", uuid4Hex())
            .put(
                "client",
                JSONObject()
                    .put("name", CLIENT_NAME)
                    .put("version", CLIENT_PROTOCOL_VERSION)
            )
            .putProfile(profile)
        val response = gateway.call("session.create", params, timeouts.rpcMs)
        if (profile.isNotBlank() && isInvalidParams(response)) {
            // Not retried without the profile: the prompt would silently go to another agent.
            throw HermesException(HermesClient.SWITCH_AGENTS_MESSAGE)
        }
        if (hasRpcError(response)) {
            throw HermesException(extractTurnError(response, profile, "Failed to create session"))
        }
        val sessionId = response.optJSONObject("result")?.optNonNullString("session_id").orEmpty()
        if (sessionId.isEmpty()) {
            throw HermesException("Gateway returned no session_id")
        }
        if (session.isUnchanged && !session.replace("", sessionId)) {
            // Cleared in the very moment of saving: take our id out again (a no-op if it is gone).
            sessions.compareAndSetSession(sessionId, "")
        }
        return sessionId
    }

    private fun submitParams(
        sessionId: String,
        promptText: String,
        voiceTurn: Boolean,
        profile: String,
    ): JSONObject {
        val params = JSONObject()
            .put("session_id", sessionId)
            .put("text", promptText)
            .put("submission_id", uuid4Hex())
            .putProfile(profile)
        if (voiceTurn) params.put("voice_turn", true)
        return params
    }

    private companion object {
        const val CLIENT_NAME = "hermes-voice"
        const val CLIENT_PROTOCOL_VERSION = "0.1.0"
    }
}

/**
 * One gateway WebSocket: JSON-RPC 2.0 requests from the client and `event` notifications from the
 * server. May be prepared ahead of time and have a [GatewayTurn] attached when submitting.
 */
internal class GatewayConnection : WebSocketListener() {
    private val nextRpcId = AtomicLong(0L)
    private val ready = CompletableDeferred<Unit>()
    private val pendingRpc = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    private val stateLock = Any()
    private var socket: WebSocket? = null
    private var turn: GatewayTurn? = null
    private var terminalError: Throwable? = null
    private var closed = false
    private var cancelled = false

    val isUsable: Boolean
        get() = synchronized(stateLock) {
            socket != null && turn == null && !closed && !cancelled && terminalError == null
        }

    fun open(webSockets: WebSocket.Factory, request: Request) {
        val opened = webSockets.newWebSocket(request, this)
        val shouldCancel: Boolean
        val shouldClose: Boolean
        synchronized(stateLock) {
            socket = opened
            shouldCancel = cancelled
            shouldClose = !cancelled && closed
        }
        if (shouldCancel) {
            opened.cancel()
        } else if (shouldClose) {
            opened.close(1000, "done")
        }
    }

    /** Attaches [turn] to an open, unused connection. Returns false if already used, closed, or failed. */
    fun attachTurn(turn: GatewayTurn): Boolean = synchronized(stateLock) {
        if (this.turn != null || closed || cancelled || terminalError != null) {
            return false
        }
        this.turn = turn
        true
    }

    /** Graceful close after a finished turn or an unused prepare. Safe to call repeatedly. */
    fun close() {
        val target = synchronized(stateLock) {
            if (closed || cancelled) return
            closed = true
            socket
        }
        target?.close(1000, "done")
    }

    /** Drops the connection at once, so a dead one does not linger until the ping timeout. Safe to call repeatedly. */
    fun cancel() {
        val target = synchronized(stateLock) {
            if (cancelled) return
            cancelled = true
            socket
        }
        target?.cancel()
    }

    suspend fun awaitReady(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { ready.await() }
            ?: throw HermesException("Gateway did not become ready in time")
    }

    /** Sends a request; the returned response may be awaited or ignored. */
    fun request(method: String, params: JSONObject): Deferred<JSONObject> {
        val currentSocket = synchronized(stateLock) {
            if (closed || cancelled) throw HermesException("Connection closed")
            terminalError?.let { throw it }
            socket ?: throw HermesException("Connection not open")
        }
        val id = nextRpcId.incrementAndGet()
        val response = CompletableDeferred<JSONObject>()
        pendingRpc[id] = response
        val racedError = synchronized(stateLock) { terminalError }
        if (racedError != null) {
            pendingRpc.remove(id)
            throw racedError
        }
        if (!currentSocket.send(requestFrame(id, method, params))) {
            pendingRpc.remove(id)
            throw HermesException("Failed to send $method")
        }
        return response
    }

    suspend fun await(response: Deferred<JSONObject>, method: String, timeoutMs: Long): JSONObject =
        withTimeoutOrNull(timeoutMs) { response.await() }
            ?: throw HermesException("Timed out waiting for $method")

    suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject =
        await(request(method, params), method, timeoutMs)

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (text.length > MAX_FRAME_CHARS) {
            failAll(HermesException("Gateway frame too large"))
            webSocket.cancel()
            Log.w(LOG_TAG, "gateway frame too large: ${text.length} chars")
            return
        }
        val frame = parseJsonOrNull(text) ?: return
        if (frame.has("method")) {
            if (frame.optNonNullString("method") == "event") {
                val params = frame.optJSONObject("params") ?: return
                if (params.optNonNullString("type") == "gateway.ready") {
                    ready.complete(Unit)
                } else {
                    synchronized(stateLock) { turn }?.onEvent(params)
                }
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
        val suffix = if (reason.isNotBlank()) ": $reason" else ""
        failAll(HermesException("Connection closed ($code$suffix)"))
    }

    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
        failAll(HermesException("Connection closed ($code)"))
    }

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

    /** Fails whatever is still waiting; anything already completed keeps its result. */
    private fun failAll(error: Throwable) {
        val currentTurn = synchronized(stateLock) {
            if (terminalError == null) terminalError = error
            turn
        }
        ready.completeExceptionally(error)
        currentTurn?.fail(error)
        for ((_, response) in pendingRpc) {
            response.completeExceptionally(error)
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

    companion object {
        const val MAX_FRAME_CHARS = 4 * 1024 * 1024
    }
}

private fun uuid4Hex(): String = UUID.randomUUID().toString().replace("-", "")
