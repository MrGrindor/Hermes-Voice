package com.hermesvoice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal enum class SpeakStreamResult {
    Played,

    /** Some audio was played, but the stream ended without the server's `end` frame. */
    Interrupted,

    /** Nothing was played, so the reply may still be spoken another way. */
    Fallback,
    Stopped,
}

/** Minimal audio playback sink for [SpeakStream] so protocol and drain logic stay JVM-testable. */
internal interface StreamAudioSink {
    fun play()
    fun write(bytes: ByteArray): Int
    val playbackHeadFrames: Long
    fun endOfStream()
    fun stopImmediate()
    fun release()
}

/**
 * Owns one `/api/audio/speak-stream` WebSocket and its `AudioTrack` playback: feeds incremental
 * text chunks to the server, streams returned int16 PCM onto a dedicated writer thread, holds
 * speech audio focus while playing, and cleans up exactly once on completion, fallback, or stop.
 * When everything received was played but the stream stays open (the assistant is running a tool),
 * focus is given back until the next audio arrives.
 */
internal class SpeakStream internal constructor(
    private val url: String,
    private val webSockets: WebSocket.Factory,
    private val createSink: (sampleRate: Int, channels: Int) -> StreamAudioSink,
    private val createFocus: () -> FocusHold,
    private val sleepMs: (Long) -> Unit = Thread::sleep,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    /** How long the server may stay silent once all text was sent. */
    private val stallTimeoutMs: Long = 15_000L,
    /** How long the writer waits for more audio before it checks whether playback has caught up. */
    private val idlePollMs: Long = 200L,
) {
    constructor(
        url: String,
        context: Context,
        webSockets: WebSocket.Factory = HermesHttp.webSocket,
    ) : this(
        url = url,
        webSockets = webSockets,
        createSink = { sampleRate, channels -> AndroidAudioTrackSink.create(sampleRate, channels) },
        createFocus = { FocusHold.forSpeech(context.applicationContext ?: context) },
    )

    private sealed interface WriterCommand {
        data class StartAudio(val sampleRate: Int, val channels: Int) : WriterCommand
        data class Pcm(val bytes: ByteArray) : WriterCommand
        /** No more audio; [clean] when the server said so itself. */
        data class End(val clean: Boolean) : WriterCommand
        data object Fallback : WriterCommand
        data object Stop : WriterCommand
    }

    private val stateLock = Any()
    private val queue = LinkedBlockingQueue<WriterCommand>()
    private val resultDeferred = CompletableDeferred<SpeakStreamResult>()
    private val queuedPcmBytes = AtomicLong(0L)
    @Volatile private var lastFrameMs = 0L

    private var socket: WebSocket? = null
    private var writerThread: Thread? = null
    private var watchdogThread: Thread? = null
    private var activeSink: StreamAudioSink? = null
    private var activeFocus: FocusHold? = null

    private var started = false
    private var finishedFeeding = false
    private var stopped = false

    /** An [WriterCommand.End] is queued: the first one counts and later frames are ignored. */
    private var endReceived = false
    private var terminal = false
    private var terminalResult: SpeakStreamResult? = null

    private var onStartFrameCallback: () -> Unit = {}
    private var onStartedCallback: () -> Unit = {}
    private var onFocusLostCallback: () -> Unit = {}
    private var onAudioIdleCallback: () -> Unit = {}
    private var onAudioActiveCallback: () -> Unit = {}
    private var onStartFrameFired = false
    private var onStartedFired = false

    val isAlreadyFallback: Boolean
        get() = synchronized(stateLock) { terminal && terminalResult == SpeakStreamResult.Fallback }

    /**
     * Opens the WebSocket and starts the PCM writer thread. Returns false if opening failed.
     * [onAudioIdle] is called when all audio so far was played and the stream is still open,
     * [onAudioActive] when playback goes on after that; both on the writer thread.
     */
    fun start(
        onStartFrame: () -> Unit = {},
        onStarted: () -> Unit = {},
        onFocusLost: () -> Unit = {},
        onAudioIdle: () -> Unit = {},
        onAudioActive: () -> Unit = {},
    ): Boolean {
        val request = try {
            Request.Builder().url(url).build()
        } catch (_: Exception) {
            resolveWithoutWriter(SpeakStreamResult.Fallback)
            return false
        }

        val thread: Thread
        synchronized(stateLock) {
            if (started || stopped || terminal) return false
            started = true
            onStartFrameCallback = onStartFrame
            onStartedCallback = onStarted
            onFocusLostCallback = onFocusLost
            onAudioIdleCallback = onAudioIdle
            onAudioActiveCallback = onAudioActive
            thread = Thread(::runWriter, "hermes-speak-stream").apply { isDaemon = true }
            writerThread = thread
        }
        thread.start()

        val opened = try {
            webSockets.newWebSocket(request, SocketListener())
        } catch (_: Exception) {
            queue.offer(WriterCommand.Fallback)
            return false
        }

        val cancelNow = synchronized(stateLock) {
            socket = opened
            stopped || terminal
        }
        if (cancelNow) {
            opened.cancel()
        }
        return true
    }

    /** Sends an incremental text chunk; ignores empty strings and no-ops after finish/stop. */
    fun feed(text: String) {
        if (text.isEmpty()) return
        val ws = synchronized(stateLock) {
            if (!started || finishedFeeding || stopped || terminal) return
            socket ?: return
        }
        ws.send(JSONObject().put("text", text).toString())
    }

    /** Tells the server no more text is coming for this reply. */
    fun finish() {
        val ws = synchronized(stateLock) {
            if (!started || finishedFeeding || stopped || terminal) return
            finishedFeeding = true
            socket ?: return
        }
        ws.send(JSONObject().put("done", true).toString())
        startStallWatchdog()
    }

    /** Only from here on: before that, silence just means the assistant is still working. */
    private fun startStallWatchdog() {
        val thread = synchronized(stateLock) {
            if (stopped || terminal || endReceived) return
            lastFrameMs = clockMs()
            Thread(::watchForStall, "hermes-speak-watchdog").apply { isDaemon = true }
                .also { watchdogThread = it }
        }
        thread.start()
    }

    private fun watchForStall() {
        while (true) {
            synchronized(stateLock) {
                if (stopped || terminal || endReceived) return
            }
            val remainingMs = lastFrameMs + stallTimeoutMs - clockMs()
            if (remainingMs <= 0L) {
                endAudio(clean = false)
                return
            }
            try {
                sleepMs(remainingMs)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /** Lets the writer play what is queued and then finish. */
    private fun endAudio(clean: Boolean) {
        synchronized(stateLock) {
            if (endReceived) return
            endReceived = true
            queue.offer(WriterCommand.End(clean))
        }
    }

    /** Barge-in / cancellation: stops audio immediately, cancels the socket, releases focus. */
    fun stop() {
        stopInternal(fromFocusLoss = false)
    }

    private fun stopFromFocusLoss() {
        stopInternal(fromFocusLoss = true)
    }

    private fun stopInternal(fromFocusLoss: Boolean) {
        val ws: WebSocket?
        val sink: StreamAudioSink?
        val focus: FocusHold?
        val thread: Thread?
        val focusLostCallback: (() -> Unit)?
        synchronized(stateLock) {
            if (stopped || terminal) return
            stopped = true
            terminal = true
            terminalResult = SpeakStreamResult.Stopped
            ws = socket
            sink = activeSink
            focus = activeFocus
            thread = writerThread
            focusLostCallback = if (fromFocusLoss) onFocusLostCallback else null
        }
        try {
            ws?.send(JSONObject().put("stop", true).toString())
        } catch (_: Exception) {
        }
        try {
            ws?.cancel()
        } catch (_: Exception) {
        }
        try {
            sink?.stopImmediate()
        } catch (_: Exception) {
        }
        focus?.release()
        queue.offer(WriterCommand.Stop)
        thread?.interrupt()
        resultDeferred.complete(SpeakStreamResult.Stopped)
        focusLostCallback?.invoke()
    }

    /** Suspends until playback drains, falls back, or is stopped. Cancelling stops the stream. */
    suspend fun awaitResult(): SpeakStreamResult {
        val neverStarted = synchronized(stateLock) { !started && !stopped && !terminal }
        if (neverStarted) {
            resolveWithoutWriter(SpeakStreamResult.Fallback)
            return SpeakStreamResult.Fallback
        }
        return try {
            resultDeferred.await()
        } catch (e: CancellationException) {
            stop()
            throw e
        }
    }

    private fun resolveWithoutWriter(result: SpeakStreamResult) {
        synchronized(stateLock) {
            if (terminal) return
            terminal = true
            terminalResult = result
        }
        resultDeferred.complete(result)
    }

    private fun isStopped(): Boolean = synchronized(stateLock) { stopped }

    private fun fireOnStartFrameOnce() {
        val cb = synchronized(stateLock) {
            if (onStartFrameFired || stopped) null else {
                onStartFrameFired = true
                onStartFrameCallback
            }
        }
        cb?.invoke()
    }

    private fun fireOnStartedOnce() {
        val cb = synchronized(stateLock) {
            if (onStartedFired || stopped) null else {
                onStartedFired = true
                onStartedCallback
            }
        }
        cb?.invoke()
    }

    private fun fireUnlessStopped(callback: () -> Unit) {
        val live = synchronized(stateLock) { !stopped && !terminal }
        if (live) callback()
    }

    private fun runWriter() {
        var sink: StreamAudioSink? = null
        var focus: FocusHold? = null
        var sampleRate = 0
        var channels = 0
        var frameBytes = 2
        var totalBytesWritten = 0L
        var outcome = SpeakStreamResult.Fallback
        var carry = ByteArray(0)
        var idle = false

        try {
            while (!isStopped()) {
                val cmd = try {
                    if (sink != null && !idle) queue.poll(idlePollMs, TimeUnit.MILLISECONDS) else queue.take()
                } catch (_: InterruptedException) {
                    break
                }
                if (cmd == null) {
                    val playedOut = sink != null && sink.playbackHeadFrames >= totalBytesWritten / frameBytes
                    if (!playedOut) continue
                    idle = true
                    // Unless a stop got here first: that releases the focus itself.
                    synchronized(stateLock) { if (!stopped) activeFocus = null }
                    focus?.release()
                    focus = null
                    fireUnlessStopped(onAudioIdleCallback)
                    continue
                }

                when (cmd) {
                    is WriterCommand.StartAudio -> {
                        if (sink != null || sampleRate > 0) continue
                        if (cmd.sampleRate <= 0 || cmd.channels !in 1..2) {
                            outcome = SpeakStreamResult.Fallback
                            break
                        }
                        sampleRate = cmd.sampleRate
                        channels = cmd.channels
                        frameBytes = cmd.channels * BYTES_PER_SAMPLE
                    }

                    is WriterCommand.Pcm -> {
                        queuedPcmBytes.addAndGet(-cmd.bytes.size.toLong())
                        if (cmd.bytes.isEmpty()) continue
                        if (sampleRate <= 0 || channels !in 1..2) continue
                        // AudioTrack writes whole frames only: carry a trailing partial frame over
                        // to the next chunk (provider chunks can have any byte length).
                        val combined = if (carry.isEmpty()) cmd.bytes else carry + cmd.bytes
                        val alignedLen = combined.size - (combined.size % frameBytes)
                        if (alignedLen == 0) {
                            carry = combined
                            continue
                        }
                        val toWrite = if (alignedLen == combined.size) combined else combined.copyOf(alignedLen)
                        carry = if (alignedLen == combined.size) ByteArray(0) else combined.copyOfRange(alignedLen, combined.size)
                        if (sink == null) {
                            fireOnStartFrameOnce()
                            val createdSink = createSink(sampleRate, channels)
                            val createdFocus = createFocus()
                            val aborted = synchronized(stateLock) {
                                if (stopped) {
                                    true
                                } else {
                                    activeSink = createdSink
                                    activeFocus = createdFocus
                                    false
                                }
                            }
                            if (aborted) {
                                createdSink.release()
                                createdFocus.release()
                                break
                            }
                            sink = createdSink
                            focus = createdFocus

                            // Losing audio focus (e.g. a phone call) ends speech cleanly.
                            createdFocus.acquire(onLost = ::stopFromFocusLoss)
                            if (isStopped()) break
                            createdSink.play()
                            if (isStopped()) break
                            fireOnStartedOnce()
                        } else if (idle) {
                            val newFocus = createFocus()
                            val aborted = synchronized(stateLock) {
                                if (!stopped) activeFocus = newFocus
                                stopped
                            }
                            if (aborted) break
                            focus = newFocus
                            newFocus.acquire(onLost = ::stopFromFocusLoss)
                            if (isStopped()) break
                            idle = false
                            fireUnlessStopped(onAudioActiveCallback)
                        }
                        val currentSink = sink ?: continue
                        val written = currentSink.write(toWrite)
                        if (written > 0) {
                            totalBytesWritten += written
                        } else if (!isStopped()) {
                            outcome = if (totalBytesWritten > 0L) {
                                SpeakStreamResult.Interrupted
                            } else {
                                SpeakStreamResult.Fallback
                            }
                            break
                        }
                    }

                    is WriterCommand.End -> {
                        carry = ByteArray(0) // a trailing half-frame is not playable
                        if (totalBytesWritten > 0L && sink != null) {
                            val totalFrames = totalBytesWritten / frameBytes
                            drainAudio(sink, totalFrames, sampleRate)
                            outcome = if (isStopped()) {
                                SpeakStreamResult.Stopped
                            } else if (cmd.clean) {
                                SpeakStreamResult.Played
                            } else {
                                SpeakStreamResult.Interrupted
                            }
                        } else {
                            outcome = SpeakStreamResult.Fallback
                        }
                        break
                    }

                    is WriterCommand.Fallback -> {
                        outcome = if (totalBytesWritten > 0L) {
                            SpeakStreamResult.Interrupted
                        } else {
                            SpeakStreamResult.Fallback
                        }
                        break
                    }

                    is WriterCommand.Stop -> {
                        outcome = SpeakStreamResult.Stopped
                        break
                    }
                }
            }
        } catch (_: Exception) {
            outcome = if (isStopped()) {
                SpeakStreamResult.Stopped
            } else if (totalBytesWritten > 0L) {
                SpeakStreamResult.Interrupted
            } else {
                SpeakStreamResult.Fallback
            }
        } finally {
            val ws: WebSocket?
            val watchdog: Thread?
            val finalResult: SpeakStreamResult
            synchronized(stateLock) {
                activeSink = null
                activeFocus = null
                ws = socket
                watchdog = watchdogThread
                finalResult = if (stopped) {
                    terminal = true
                    terminalResult = SpeakStreamResult.Stopped
                    SpeakStreamResult.Stopped
                } else {
                    terminal = true
                    terminalResult = outcome
                    outcome
                }
            }
            watchdog?.interrupt()
            try {
                sink?.release()
            } catch (_: Exception) {
            }
            focus?.release()
            if (finalResult != SpeakStreamResult.Stopped) {
                try {
                    ws?.close(1000, "done")
                } catch (_: Exception) {
                }
            }
            resultDeferred.complete(finalResult)
        }
    }

    private fun drainAudio(sink: StreamAudioSink, totalFrames: Long, sampleRate: Int) {
        if (totalFrames <= 0L || sampleRate <= 0) return
        val headBefore = sink.playbackHeadFrames
        val remaining = (totalFrames - headBefore).coerceAtLeast(0L)
        sink.endOfStream()
        if (remaining <= 0L) return
        // When nothing had played yet (a very short reply), allow extra output start-up time.
        val marginMs = if (headBefore == 0L) DRAIN_START_MARGIN_MS else DRAIN_MARGIN_MS
        val waitMs = ((remaining * 1_000L / sampleRate) + marginMs).coerceAtMost(DRAIN_MAX_WAIT_MS)
        val startMs = clockMs()
        while (!isStopped()) {
            val elapsed = clockMs() - startMs
            if (elapsed >= waitMs) return
            val step = (waitMs - elapsed).coerceAtMost(DRAIN_POLL_MS)
            try {
                sleepMs(step)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private inner class SocketListener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            lastFrameMs = clockMs()
            val frame = parseJsonOrNull(text) ?: return
            when (frame.optNonNullString("type")) {
                "start" -> {
                    val sampleRate = frame.optInt("sample_rate", 0)
                    val channels = frame.optInt("channels", 1)
                    queue.offer(WriterCommand.StartAudio(sampleRate, channels))
                }
                "end" -> {
                    endAudio(clean = true)
                    webSocket.close(1000, "done")
                }
                "fallback" -> {
                    queue.offer(WriterCommand.Fallback)
                    webSocket.close(1000, "fallback")
                }
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            lastFrameMs = clockMs()
            if (bytes.size == 0 || synchronized(stateLock) { endReceived }) return
            if (queuedPcmBytes.get() + bytes.size > MAX_QUEUED_PCM_BYTES) {
                // Far more audio than playback can take: play what is here instead of hoarding it.
                endAudio(clean = false)
                webSocket.close(1000, "too much audio")
                return
            }
            queuedPcmBytes.addAndGet(bytes.size.toLong())
            queue.offer(WriterCommand.Pcm(bytes.toByteArray()))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
            endAudio(clean = false)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            endAudio(clean = false)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            endAudio(clean = false)
        }
    }

    internal companion object {
        const val BYTES_PER_SAMPLE = 2

        /** Most received audio waiting to be played: about 87 s at 24 kHz mono. */
        const val MAX_QUEUED_PCM_BYTES = 4L * 1024 * 1024
        const val DRAIN_POLL_MS = 25L
        const val DRAIN_MARGIN_MS = 150L
        const val DRAIN_START_MARGIN_MS = 400L
        const val DRAIN_MAX_WAIT_MS = 5_000L

        /** Buffer size for streaming int16 PCM: max(minBufferSize, ~200 ms), frame-aligned. */
        fun bufferSizeBytes(sampleRate: Int, channels: Int, minBufferSize: Int): Int {
            val frameBytes = channels * BYTES_PER_SAMPLE
            val target200ms = ((sampleRate.toLong() * channels * BYTES_PER_SAMPLE) / 5L).toInt()
            val alignedTarget = ((target200ms + frameBytes - 1) / frameBytes) * frameBytes
            return maxOf(minBufferSize, alignedTarget)
        }
    }
}

private class AndroidAudioTrackSink(
    private val track: AudioTrack,
) : StreamAudioSink {
    private val lock = Any()
    @Volatile private var stopped = false
    private var ended = false
    private var released = false

    override fun play() {
        synchronized(lock) {
            if (released || stopped || ended) return
            track.play()
        }
    }

    override fun write(bytes: ByteArray): Int {
        var offset = 0
        while (offset < bytes.size && !stopped) {
            val n = track.write(bytes, offset, bytes.size - offset, AudioTrack.WRITE_BLOCKING)
            if (n <= 0) return if (offset > 0) offset else n
            offset += n
        }
        return offset
    }

    override val playbackHeadFrames: Long
        get() = synchronized(lock) {
            if (released) 0L else track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
        }

    override fun endOfStream() {
        synchronized(lock) {
            if (released || stopped || ended) return
            ended = true
            try {
                track.stop()
            } catch (_: Exception) {
            }
        }
    }

    override fun stopImmediate() {
        synchronized(lock) {
            stopped = true
            if (released) return
            try {
                track.pause()
            } catch (_: Exception) {
            }
            try {
                track.flush()
            } catch (_: Exception) {
            }
            if (!ended) {
                try {
                    track.stop()
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun release() {
        synchronized(lock) {
            stopped = true
            if (released) return
            released = true
            if (!ended) {
                try {
                    track.stop()
                } catch (_: Exception) {
                }
            }
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        fun create(sampleRate: Int, channels: Int): AndroidAudioTrackSink {
            val channelMask = when (channels) {
                1 -> AudioFormat.CHANNEL_OUT_MONO
                2 -> AudioFormat.CHANNEL_OUT_STEREO
                else -> throw IllegalArgumentException("Unsupported channel count: $channels")
            }
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) {
                throw IllegalStateException("AudioTrack minBufferSize error: $minBuf")
            }
            val bufferSize = SpeakStream.bufferSizeBytes(sampleRate, channels, minBuf)
            val track = AudioTrack.Builder()
                .setAudioAttributes(ASSISTANT_SPEECH)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(channelMask)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED) {
                track.release()
                throw IllegalStateException("AudioTrack failed to initialize")
            }
            return AndroidAudioTrackSink(track)
        }
    }
}

/**
 * Coordinates opening a [SpeakStream] concurrently with a gateway turn, filtering incremental
 * accumulated reply text through [SpeakableText], buffering early deltas that arrive before the
 * socket opens, and stopping cleanly on cancellation or barge-in.
 */
internal class SpeakStreamSession(
    scope: CoroutineScope,
    private val open: suspend () -> SpeakStream?,
    private val onFirstFeed: () -> Unit = {},
    private val onStartFrame: () -> Unit = {},
    private val onStarted: () -> Unit = {},
    private val onFocusLost: () -> Unit = {},
    private val onAudioIdle: () -> Unit = {},
    private val onAudioActive: () -> Unit = {},
) {
    private val lock = Any()
    private val filter = SpeakableText()
    private val pendingChunks = ArrayList<String>()
    private var fedLength = 0
    private var fedAnyText = false
    private var firstFeedMarked = false
    private var stream: SpeakStream? = null
    private var openDone = false
    private var finished = false
    private var closed = false

    private val openJob: Job = scope.launch(Dispatchers.IO) {
        val opened = try {
            open()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val startedOk = if (opened != null && synchronized(lock) { !closed && !finished }) {
            opened.start(
                onStartFrame = onStartFrame,
                onStarted = onStarted,
                onFocusLost = onFocusLost,
                onAudioIdle = onAudioIdle,
                onAudioActive = onAudioActive,
            )
        } else {
            false
        }
        var toStop: SpeakStream? = null
        synchronized(lock) {
            openDone = true
            if (opened != null && startedOk && !closed && !finished) {
                stream = opened
                if (pendingChunks.isNotEmpty()) {
                    if (!firstFeedMarked) {
                        firstFeedMarked = true
                        onFirstFeed()
                    }
                    for (chunk in pendingChunks) {
                        opened.feed(chunk)
                    }
                    pendingChunks.clear()
                }
            } else {
                pendingChunks.clear()
                toStop = opened
            }
        }
        toStop?.stop()
    }

    /** Takes the accumulated text from `onDelta`, feeds the new suffix through [SpeakableText]. */
    fun onAccumulatedDelta(accumulated: String) {
        synchronized(lock) {
            if (closed || finished || accumulated.length <= fedLength) return
            val delta = accumulated.substring(fedLength)
            fedLength = accumulated.length
            val speakable = filter.feed(delta)
            if (speakable.isEmpty()) return
            // The line breaks around a suppressed block are not something to say.
            if (speakable.isNotBlank()) fedAnyText = true
            val current = stream
            if (current != null) {
                if (!firstFeedMarked) {
                    firstFeedMarked = true
                    onFirstFeed()
                }
                current.feed(speakable)
            } else if (!openDone) {
                pendingChunks.add(speakable)
            }
        }
    }

    /** True once a stream is open and has not already failed/fallen back or stopped. */
    fun hasActiveStream(): Boolean = synchronized(lock) {
        val current = stream
        current != null && !closed && !current.isAlreadyFallback
    }

    /**
     * Flushes any held text from [SpeakableText], signals end-of-text to the stream, and awaits
     * the playback result. Returns [SpeakStreamResult.Fallback] if the stream never opened or
     * already fell back, or [SpeakStreamResult.Stopped] if already stopped.
     */
    suspend fun finishAndAwait(fallbackText: String): SpeakStreamResult {
        val target: SpeakStream?
        var immediateResult: SpeakStreamResult? = null
        synchronized(lock) {
            finished = true
            val tail = filter.finish()
            val current = stream
            if (closed) {
                pendingChunks.clear()
                target = null
                immediateResult = SpeakStreamResult.Stopped
            } else if (current == null || current.isAlreadyFallback) {
                pendingChunks.clear()
                target = null
                immediateResult = SpeakStreamResult.Fallback
            } else {
                if (tail.isNotBlank()) {
                    fedAnyText = true
                    if (!firstFeedMarked) {
                        firstFeedMarked = true
                        onFirstFeed()
                    }
                    current.feed(tail)
                } else if (!fedAnyText && fallbackText.isNotBlank()) {
                    fedAnyText = true
                    if (!firstFeedMarked) {
                        firstFeedMarked = true
                        onFirstFeed()
                    }
                    current.feed(fallbackText)
                }
                current.finish()
                target = current
            }
        }
        if (immediateResult != null) {
            openJob.cancel()
            return immediateResult
        }
        return target!!.awaitResult()
    }

    /** Cancels any pending open and stops the active stream. Safe to call repeatedly. */
    fun stop() {
        val toStop = synchronized(lock) {
            if (closed) return
            closed = true
            pendingChunks.clear()
            val current = stream
            stream = null
            current
        }
        openJob.cancel()
        toStop?.stop()
    }
}
