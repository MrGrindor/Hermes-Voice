package com.hermesvoice

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject

/** Final transcript from a live stream, or [Unavailable] when the file upload must be used. */
internal sealed interface TranscribeOutcome {
    data class Transcript(val text: String) : TranscribeOutcome
    data object Unavailable : TranscribeOutcome
}

/**
 * Owns one `/api/audio/transcribe-stream` WebSocket. Audio is 16 kHz mono s16le PCM, fed while
 * the microphone records; the server replies with partials and one final transcript after `eos`.
 * A failure or timeout resolves to [TranscribeOutcome.Unavailable] and the caller falls back to
 * `POST /api/audio/transcribe`.
 */
internal class TranscribeStream internal constructor(
    private val url: String,
    private val webSockets: WebSocket.Factory,
    private val openTimeoutMs: Long = 1_500L,
    private val finalTimeoutMs: Long = 4_000L,
) {
    constructor(url: String) : this(url, HermesHttp.webSocket)

    private val lock = Any()
    private val pending = ArrayDeque<ByteArray>()
    private val opened = CompletableDeferred<Boolean>()
    private val result = CompletableDeferred<TranscribeOutcome>()
    private var socket: WebSocket? = null
    private var isOpen = false
    private var finished = false
    private var eosSent = false
    private var cancelled = false

    /** Opens the WebSocket. False means the stream can never be used. */
    fun start(): Boolean {
        val request = try {
            Request.Builder().url(url).build()
        } catch (_: Exception) {
            fail()
            return false
        }
        val ws = try {
            webSockets.newWebSocket(request, Listener())
        } catch (_: Exception) {
            fail()
            return false
        }
        synchronized(lock) {
            if (cancelled) {
                ws.cancel()
                return false
            }
            socket = ws
        }
        return true
    }

    /** Queues, or sends if already open, one chunk of s16le PCM. */
    fun feed(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            if (cancelled || finished) return
            val ws = socket
            if (isOpen && ws != null) {
                ws.send(bytes.toByteString())
            } else {
                pending.addLast(bytes.copyOf())
            }
        }
    }

    /** Sends `eos` and waits for the final transcript (or reports that the fallback is needed). */
    suspend fun finish(): TranscribeOutcome {
        val needsOpen = synchronized(lock) {
            if (cancelled) return TranscribeOutcome.Unavailable
            if (finished) false
            else {
                finished = true
                if (isOpen) {
                    drainAndEosLocked()
                    false
                } else {
                    true
                }
            }
        }
        if (needsOpen) {
            val didOpen = withTimeoutOrNull(openTimeoutMs) { opened.await() } ?: false
            if (!didOpen) {
                cancel()
                return TranscribeOutcome.Unavailable
            }
            synchronized(lock) {
                if (!cancelled) drainAndEosLocked()
            }
        }
        return withTimeoutOrNull(finalTimeoutMs) { result.await() } ?: run {
            cancel()
            TranscribeOutcome.Unavailable
        }
    }

    fun cancel() {
        val ws: WebSocket?
        synchronized(lock) {
            if (cancelled) return
            cancelled = true
            pending.clear()
            ws = socket
            socket = null
            isOpen = false
            if (!opened.isCompleted) opened.complete(false)
            result.complete(TranscribeOutcome.Unavailable)
        }
        ws?.cancel()
    }

    private fun fail() {
        synchronized(lock) {
            if (!opened.isCompleted) opened.complete(false)
            result.complete(TranscribeOutcome.Unavailable)
        }
    }

    /** Caller holds [lock]; the socket is open. */
    private fun drainAndEosLocked() {
        val ws = socket ?: return
        if (!isOpen) return
        for (chunk in pending) ws.send(chunk.toByteString())
        pending.clear()
        if (!eosSent) {
            ws.send(JSONObject().put("eos", true).toString())
            eosSent = true
        }
    }

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            var cancelNow = false
            synchronized(lock) {
                if (cancelled) {
                    cancelNow = true
                } else {
                    socket = webSocket
                    isOpen = true
                    webSocket.send(JSONObject().put("sample_rate", VoiceRecorder.SAMPLE_RATE).toString())
                    for (chunk in pending) webSocket.send(chunk.toByteString())
                    pending.clear()
                    if (finished && !eosSent) {
                        webSocket.send(JSONObject().put("eos", true).toString())
                        eosSent = true
                    }
                }
            }
            if (cancelNow) {
                webSocket.cancel()
                opened.complete(false)
                result.complete(TranscribeOutcome.Unavailable)
            } else {
                opened.complete(true)
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            // parseJsonOrNull also catches StackOverflowError from deeply nested frames;
            // a bad frame is ignored so finish() still falls back to Unavailable.
            val json = parseJsonOrNull(text) ?: return
            when (json.optString("type")) {
                "final" -> result.complete(TranscribeOutcome.Transcript(json.optString("transcript")))
                "error" -> fail()
                else -> Unit // partials are not shown yet
            }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!opened.isCompleted) opened.complete(false)
            result.complete(TranscribeOutcome.Unavailable)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (!opened.isCompleted) opened.complete(false)
            result.complete(TranscribeOutcome.Unavailable)
        }
    }
}

/**
 * Coordinates one utterance's live transcription with recording: [start] opens the stream in the
 * background while the microphone is already capturing, [feed] buffers audio until it exists, and
 * [finish] returns the transcript (or [TranscribeOutcome.Unavailable] for the file fallback).
 */
internal class StreamingStt(
    private val scope: CoroutineScope,
    private val open: suspend () -> TranscribeStream?,
) {
    private val lock = Any()
    private val buffered = ArrayDeque<ByteArray>()
    private val ready = CompletableDeferred<TranscribeStream?>()
    private var stream: TranscribeStream? = null
    private var cancelled = false
    private var job: Job? = null

    fun start() {
        job = scope.launch {
            val opened = try {
                open()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            var closeNow = false
            synchronized(lock) {
                if (cancelled) {
                    closeNow = true
                } else {
                    stream = opened
                    if (opened != null) {
                        for (chunk in buffered) opened.feed(chunk)
                    }
                    buffered.clear()
                    if (!ready.isCompleted) ready.complete(opened)
                }
            }
            if (closeNow) {
                opened?.cancel()
                if (!ready.isCompleted) ready.complete(null)
            }
        }
    }

    fun feed(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        synchronized(lock) {
            if (cancelled) return
            val current = stream
            if (current != null) {
                current.feed(bytes)
                return
            }
            if (ready.isCompleted) return // opening failed
            buffered.addLast(bytes.copyOf())
        }
    }

    suspend fun finish(): TranscribeOutcome {
        val current = withTimeoutOrNull(1_500L) { ready.await() }
        if (current == null) {
            cancel()
            return TranscribeOutcome.Unavailable
        }
        return current.finish()
    }

    fun cancel() {
        val current: TranscribeStream?
        synchronized(lock) {
            if (cancelled) return
            cancelled = true
            buffered.clear()
            current = stream
            stream = null
            if (!ready.isCompleted) ready.complete(null)
        }
        job?.cancel()
        current?.cancel()
    }
}
