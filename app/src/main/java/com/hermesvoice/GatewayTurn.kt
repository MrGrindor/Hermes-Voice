package com.hermesvoice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.selects.select
import org.json.JSONObject

/** How a turn ended: the reply text, or why there is none. */
internal sealed interface TurnResult {
    data class Reply(val text: String) : TurnResult
    data class Failed(val message: String) : TurnResult
}

/** What [GatewayTurn.awaitReplyOrActivity] waited for. */
internal sealed interface TurnWait {
    /** The reply is ready; [GatewayTurn.awaitReply] returns (or throws) now. */
    data object ReplyReady : TurnWait

    /** Another event of our turn arrived, so it is still working. */
    data object Activity : TurnWait
}

/**
 * Reads a `message.complete` payload. The gateway reports failures here too: `outcome`
 * (`completed` / `failed` / `cancelled` / `unknown` …), `status` (`complete` / `error` /
 * `interrupted`) and sometimes `error`. Absent fields (older servers) mean success.
 */
internal fun parseCompletion(payload: JSONObject, streamedText: String): TurnResult {
    val outcome = payload.optNonNullString("outcome").lowercase()
    val status = payload.optNonNullString("status").lowercase()
    val error = errorText(payload)
    if (outcome in SUCCESS_VALUES && status in SUCCESS_VALUES && !reportsError(payload)) {
        return TurnResult.Reply(payload.optRawString("text").ifEmpty { streamedText })
    }
    val surface = payload.optJSONObject("error_surface")?.optStringValue("message").orEmpty()
    val warning = payload.optStringValue("warning")
    val message = if (outcome in STOPPED_VALUES || status in STOPPED_VALUES) {
        // "text" is only the partial answer here, never the reason.
        error.ifEmpty { surface }.ifEmpty { warning }.ifEmpty { "Run cancelled" }
    } else {
        error.ifEmpty { surface }
            .ifEmpty { payload.optStringValue("text") }
            .ifEmpty { warning }
            .ifEmpty { "Run failed" }
    }
    return TurnResult.Failed(message)
}

private val SUCCESS_VALUES = setOf("", "complete", "completed")
private val STOPPED_VALUES = setOf("cancelled", "interrupted")

/** `error` as plain text, whether the server sent a string or an object with a `message`; else "". */
private fun errorText(payload: JSONObject): String =
    payload.optJSONObject("error")?.optStringValue("message")
        ?: payload.optStringValue("error")

/**
 * Whether `error` says anything, also in a form that [errorText] does not show: a string that is not
 * blank, or any object or array, which is a failure whatever it contains (and is never shown).
 */
private fun reportsError(payload: JSONObject): Boolean = when (val error = payload.opt("error")) {
    null, JSONObject.NULL -> false
    is String -> error.isNotBlank()
    else -> true
}

/** A request to the gateway: JSON-RPC method and params. */
internal class GatewayRequest(val method: String, val params: JSONObject)

/**
 * The one prompt this client submitted on a connection, and the events that belong to it.
 *
 * The gateway streams every turn of the session to all its viewers and stamps turn events with
 * `params.admission_id`. Our id is only known from the `prompt.submit` response, which events may
 * overtake: events are dropped before [submitting], held until [admitted], then matched by id.
 */
internal class GatewayTurn(
    private val streamedText: StreamedText,
    private val onStatus: (String) -> Unit,
) {
    private enum class Stage { NotSubmitted, AwaitingAdmission, Admitted }

    private val lock = Any()
    private var stage = Stage.NotSubmitted
    private var sessionId = ""
    private var admissionId = ""
    private var generation: Long? = null
    private val heldEvents = ArrayDeque<JSONObject>()
    private val reply = CompletableDeferred<String>()
    /** Signalled for every accepted event of our turn; conflated, so a burst counts as one. */
    private val activity = Channel<Unit>(Channel.CONFLATED)

    val isFinished: Boolean get() = reply.isCompleted
    val isAdmitted: Boolean get() = synchronized(lock) { stage == Stage.Admitted }

    suspend fun awaitReply(): String = reply.await()

    /**
     * Waits for the reply or the next activity of our turn, whichever comes first. The reply itself
     * stays awaitable through [awaitReply]; a failed reply fails this call (or [awaitReply]) too.
     */
    suspend fun awaitReplyOrActivity(): TurnWait = select {
        activity.onReceive { TurnWait.Activity }
        reply.onAwait { TurnWait.ReplyReady }
    }

    fun fail(error: Throwable) {
        reply.completeExceptionally(error)
    }

    /** Call right before `prompt.submit` is sent, also when it is sent again after a refusal. */
    fun submitting(sessionId: String) = synchronized(lock) {
        this.sessionId = sessionId
        stage = Stage.AwaitingAdmission
        heldEvents.clear() // from before a refused attempt, so not ours
    }

    /** The successful `prompt.submit` result: adopts our ids and replays the held events. */
    fun admitted(receipt: JSONObject) = synchronized(lock) {
        if (stage != Stage.AwaitingAdmission) return@synchronized
        admissionId = receipt.optNonNullString("admission_id")
        generation = receipt.optGeneration()
        stage = Stage.Admitted
        heldEvents.forEach(::handle)
        heldEvents.clear()
        activity.trySend(Unit)
    }

    /** Any `event` notification's params. */
    fun onEvent(params: JSONObject) = synchronized(lock) {
        if (params.optNonNullString("type") !in TURN_EVENTS) return@synchronized
        when (stage) {
            Stage.NotSubmitted -> Unit // an earlier turn of this session
            Stage.AwaitingAdmission -> {
                if (heldEvents.size >= MAX_HELD_EVENTS) heldEvents.removeFirst()
                heldEvents.addLast(params)
            }
            Stage.Admitted -> handle(params)
        }
    }

    /**
     * What stops this turn on the server, or null when it was not admitted. `session.interrupt` is
     * fenced on the running turn's `execution_generation`; a turn still queued behind another one
     * has none, and interrupting would hit that other turn, so it is withdrawn by its admission id.
     * A non-blank [profile] names the profile the session belongs to.
     */
    fun stopRequest(profile: String = ""): GatewayRequest? = synchronized(lock) {
        if (stage != Stage.Admitted) return@synchronized null
        val params = JSONObject().put("session_id", sessionId).putProfile(profile)
        val running = generation
        when {
            running != null -> GatewayRequest("session.interrupt", params.put("execution_generation", running))
            admissionId.isNotEmpty() -> GatewayRequest("prompt.cancel", params.put("admission_id", admissionId))
            else -> GatewayRequest("session.interrupt", params) // older server without admissions
        }
    }

    private fun handle(params: JSONObject) {
        val payload = params.optJSONObject("payload") ?: JSONObject()
        if (!isOurs(params, payload)) return
        activity.trySend(Unit)
        when (val type = params.optNonNullString("type")) {
            "message.delta" ->
                // The gateway marks the end of a text segment with an explicit null.
                if (payload.has("text") && payload.isNull("text")) {
                    streamedText.segmentBreak()
                } else {
                    streamedText.append(payload.optRawString("text"))
                }
            "message.complete" -> when (val result = parseCompletion(payload, streamedText.toString())) {
                is TurnResult.Reply -> reply.complete(result.text)
                is TurnResult.Failed -> fail(HermesException(result.message))
            }
            "run.failed", "run.cancelled" -> {
                val message = errorText(payload)
                    .ifBlank { payload.optStringValue("message") }
                    .ifBlank { streamedText.toString() }
                    .ifBlank { if (type == "run.cancelled") "Run cancelled" else "Run failed" }
                fail(HermesException(message))
            }
            "tool.start" -> onStatus("Working…")
        }
    }

    /** Same rule as the server's own client: only an id that names another turn excludes an event. */
    private fun isOurs(params: JSONObject, payload: JSONObject): Boolean {
        val eventSession = params.optNonNullString("session_id")
        if (eventSession.isNotEmpty() && eventSession != sessionId) return false
        val eventAdmission = params.optNonNullString("admission_id")
            .ifEmpty { payload.optNonNullString("admission_id") }
        if (admissionId.isNotEmpty()) {
            if (eventAdmission.isEmpty()) return true
            if (eventAdmission != admissionId) return false
        }
        params.optGeneration()?.let { generation = it }
        return true
    }

    private fun JSONObject.optGeneration(): Long? =
        if (has("execution_generation") && !isNull("execution_generation")) {
            optLong("execution_generation", -1L).takeIf { it >= 0L }
        } else {
            null
        }

    companion object {
        /** Beyond this the oldest events before the admission are dropped. */
        const val MAX_HELD_EVENTS = 256

        /** `message.start` carries no text but is the first event to name the execution generation. */
        private val TURN_EVENTS = setOf(
            "message.start",
            "message.delta",
            "message.complete",
            "run.failed",
            "run.cancelled",
            "tool.start",
        )
    }
}
