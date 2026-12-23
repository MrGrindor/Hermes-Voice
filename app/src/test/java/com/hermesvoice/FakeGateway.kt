package com.hermesvoice

import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList

/**
 * In-memory gateway: records the client's requests and answers each through [onRequest], which may
 * also emit events. Handles session.resume/create and gateway.ping by default.
 */
internal class FakeGateway(
    private val ready: Boolean = true,
    private val onRequest: FakeGateway.(method: String, request: JSONObject) -> Boolean,
) : WebSocket.Factory, WebSocket {
    val requests = CopyOnWriteArrayList<JSONObject>()
    @Volatile var closed = false
    @Volatile var cancelled = false
    @Volatile var connections = 0
    @Volatile var closeCount = 0
    @Volatile var cancelCount = 0
    private lateinit var listener: WebSocketListener
    private lateinit var request: Request

    val methods: List<String> get() = requests.map { it.getString("method") }

    fun paramsOf(method: String): JSONObject =
        requests.first { it.getString("method") == method }.getJSONObject("params")

    override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
        connections++
        this.request = request
        this.listener = listener
        if (ready) receive("""{"jsonrpc":"2.0","method":"event","params":{"type":"gateway.ready","payload":{}}}""")
        return this
    }

    fun receive(frame: String) = listener.onMessage(this, frame)

    fun event(type: String, payload: String, admission: String? = null, generation: Int? = null, session: String = "s1") {
        val params = JSONObject().put("type", type).put("session_id", session).put("payload", JSONObject(payload))
        if (admission != null) params.put("admission_id", admission)
        if (generation != null) params.put("execution_generation", generation)
        receive(JSONObject().put("jsonrpc", "2.0").put("method", "event").put("params", params).toString())
    }

    fun result(request: JSONObject, result: String) =
        receive("""{"jsonrpc":"2.0","id":${request.getLong("id")},"result":$result}""")

    fun error(request: JSONObject, message: String, code: Int = 4001, reason: String? = null) {
        val error = JSONObject().put("code", code).put("message", message)
        if (reason != null) error.put("data", JSONObject().put("reason", reason))
        receive(JSONObject().put("jsonrpc", "2.0").put("id", request.getLong("id")).put("error", error).toString())
    }

    fun drop() = listener.onFailure(this, IOException("connection reset"), null)

    override fun send(text: String): Boolean {
        val frame = JSONObject(text)
        if (!frame.has("method")) return true
        requests.add(frame)
        val method = frame.getString("method")
        if (!onRequest(method, frame)) {
            when (method) {
                "session.resume", "session.create" -> result(frame, """{"session_id":"s1"}""")
                "gateway.ping" -> result(frame, """{"ok":true}""")
            }
        }
        return true
    }

    override fun send(bytes: ByteString): Boolean = false
    override fun request(): Request = request
    override fun queueSize(): Long = 0L
    override fun close(code: Int, reason: String?): Boolean = true.also {
        closed = true
        closeCount++
    }
    override fun cancel() {
        cancelled = true
        cancelCount++
    }
}

internal class FakeSessions(override var sessionId: String = "") : SessionIdStore {
    private val lock = Any()
    private var generation = 0L

    override fun clearSession() {
        synchronized(lock) {
            generation++
            sessionId = ""
        }
    }

    override fun sessionGeneration(): Long = synchronized(lock) { generation }

    override fun compareAndSetSession(expected: String, newValue: String): Boolean =
        synchronized(lock) {
            if (sessionId != expected) return false
            if (newValue != expected) generation++
            sessionId = newValue
            true
        }
}
