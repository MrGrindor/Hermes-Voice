package com.hermesvoice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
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
}

internal class GatewayTimeouts(
    val readyMs: Long = 15_000L,
    val rpcMs: Long = 15_000L,
    val turnMs: Long = 120_000L,
    /** Bounds each step of stopping an abandoned turn, which the caller has to wait for. */
    val stopMs: Long = 2_000L,
)

/** Runs one prompt turn per call, each over its own gateway WebSocket. */
internal class GatewayTurnRunner(
    private val webSockets: WebSocket.Factory,
    private val sessions: SessionIdStore,
    private val timeouts: GatewayTimeouts = GatewayTimeouts(),
) {
    suspend fun run(
        request: Request,
        promptText: String,
        onDelta: (String) -> Unit,
        onStatus: (String) -> Unit,
    ): String {
        // Events keep arriving while a cancelled turn is being stopped; its caller has moved on.
        val job = currentCoroutineContext().job
        val turn = GatewayTurn(
            onDelta = { if (job.isActive) onDelta(it) },
            onStatus = { if (job.isActive) onStatus(it) },
        )
        val gateway = GatewayConnection(turn)
        gateway.open(webSockets, request)
        var submission: Deferred<JSONObject>? = null
        var completed = false
        try {
            gateway.awaitReady(timeouts.readyMs)
            // Advertise client capabilities before session calls (FIFO over the WebSocket).
            gateway.request("client.capabilities", JSONObject().put("server_requests", true))
            val sessionId = resumeSavedSession(gateway) ?: createSession(gateway)
            val reply = try {
                // The turn timeout starts at submit.
                withTimeout(timeouts.turnMs) {
                    turn.submitting(sessionId)
                    val response = gateway.request("prompt.submit", submitParams(sessionId, promptText))
                    submission = response
                    acceptSubmission(turn, gateway.await(response, "prompt.submit", timeouts.rpcMs))
                    turn.awaitReply()
                }
            } catch (e: TimeoutCancellationException) {
                throw HermesException("Hermes took too long to answer", e)
            }
            completed = true
            if (reply.isBlank()) {
                throw HermesException("Hermes returned an empty reply")
            }
            return reply
        } finally {
            if (completed) {
                gateway.close()
            } else {
                // Without this the abandoned turn keeps running (and acting) on the server.
                withContext(NonCancellable) {
                    submission?.let { stopTurn(gateway, turn, it) }
                }
                gateway.cancel()
            }
        }
    }

    /** Best effort: stops our submitted turn on the server unless it has already ended. */
    private suspend fun stopTurn(gateway: GatewayConnection, turn: GatewayTurn, submission: Deferred<JSONObject>) {
        try {
            if (!turn.isFinished && !turn.isAdmitted) {
                // Cancelled between submit and its response, which names the turn to stop.
                val response = withTimeoutOrNull(timeouts.stopMs) { submission.await() } ?: return
                acceptSubmission(turn, response)
            }
            if (turn.isFinished) return
            val stop = turn.stopRequest() ?: return
            withTimeoutOrNull(timeouts.stopMs) { gateway.request(stop.method, stop.params).await() }
        } catch (_: Exception) {
            // The connection is gone or the prompt was refused: nothing more can be done from here.
        }
    }

    private fun acceptSubmission(turn: GatewayTurn, response: JSONObject) {
        if (hasRpcError(response)) {
            throw HermesException(extractRpcError(response, "Prompt rejected"))
        }
        turn.admitted(response.optJSONObject("result") ?: JSONObject())
    }

    /**
     * Returns the saved session id if the gateway still knows it. Forgets it only when the gateway
     * answers that it does not; a lost or slow connection fails the turn and keeps the conversation.
     */
    private suspend fun resumeSavedSession(gateway: GatewayConnection): String? {
        val savedSessionId = sessions.sessionId.trim()
        if (savedSessionId.isEmpty()) return null
        val response = gateway.call(
            "session.resume",
            JSONObject().put("session_id", savedSessionId),
            timeouts.rpcMs,
        )
        val resumedId = response.optJSONObject("result")?.optNonNullString("session_id")
        if (!hasRpcError(response) && resumedId == savedSessionId) {
            return savedSessionId
        }
        sessions.clearSession()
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
        val response = gateway.call("session.create", params, timeouts.rpcMs)
        if (hasRpcError(response)) {
            throw HermesException(extractRpcError(response, "Failed to create session"))
        }
        val sessionId = response.optJSONObject("result")?.optNonNullString("session_id").orEmpty()
        if (sessionId.isEmpty()) {
            throw HermesException("Gateway returned no session_id")
        }
        sessions.sessionId = sessionId
        return sessionId
    }

    private fun submitParams(sessionId: String, promptText: String): JSONObject = JSONObject()
        .put("session_id", sessionId)
        .put("text", promptText)
        .put("submission_id", uuid4Hex())

    private companion object {
        const val CLIENT_NAME = "hermes-voice"
        const val CLIENT_PROTOCOL_VERSION = "0.1.0"
    }
}

/**
 * One gateway WebSocket for a single [turn]: JSON-RPC 2.0 requests from the client and `event`
 * notifications from the server.
 */
private class GatewayConnection(private val turn: GatewayTurn) : WebSocketListener() {
    private val nextRpcId = AtomicLong(0L)
    private val ready = CompletableDeferred<Unit>()
    private val pendingRpc = ConcurrentHashMap<Long, CompletableDeferred<JSONObject>>()
    private lateinit var socket: WebSocket

    fun open(webSockets: WebSocket.Factory, request: Request) {
        socket = webSockets.newWebSocket(request, this)
    }

    /** Graceful close after a finished turn. */
    fun close() {
        socket.close(1000, "done")
    }

    /** Drops the connection at once, so a dead one does not linger until the ping timeout. */
    fun cancel() {
        socket.cancel()
    }

    suspend fun awaitReady(timeoutMs: Long) {
        try {
            withTimeout(timeoutMs) { ready.await() }
        } catch (e: TimeoutCancellationException) {
            throw HermesException("Gateway did not become ready in time", e)
        }
    }

    /** Sends a request; the returned response may be awaited or ignored. */
    fun request(method: String, params: JSONObject): Deferred<JSONObject> {
        val id = nextRpcId.incrementAndGet()
        val response = CompletableDeferred<JSONObject>()
        pendingRpc[id] = response
        if (!socket.send(requestFrame(id, method, params))) {
            pendingRpc.remove(id)
            throw HermesException("Failed to send $method")
        }
        return response
    }

    suspend fun await(response: Deferred<JSONObject>, method: String, timeoutMs: Long): JSONObject =
        try {
            withTimeout(timeoutMs) { response.await() }
        } catch (e: TimeoutCancellationException) {
            throw HermesException("Timed out waiting for $method", e)
        }

    suspend fun call(method: String, params: JSONObject, timeoutMs: Long): JSONObject =
        await(request(method, params), method, timeoutMs)

    override fun onMessage(webSocket: WebSocket, text: String) {
        val frame = parseJsonOrNull(text) ?: return
        if (frame.has("method")) {
            if (frame.optNonNullString("method") == "event") {
                val params = frame.optJSONObject("params") ?: return
                if (params.optNonNullString("type") == "gateway.ready") {
                    ready.complete(Unit)
                } else {
                    turn.onEvent(params)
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
        ready.completeExceptionally(error)
        turn.fail(error)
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
}

private fun uuid4Hex(): String = UUID.randomUUID().toString().replace("-", "")
