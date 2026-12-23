package com.hermesvoice

import android.media.AudioManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class SpeakStreamTest {

    private class FakeSpeakSocket(
        private val onOpen: (FakeSpeakSocket) -> Unit = {},
        private val onClientFrame: (FakeSpeakSocket, JSONObject) -> Unit = { _, _ -> },
    ) : WebSocket.Factory, WebSocket {
        val sentFrames = CopyOnWriteArrayList<JSONObject>()
        @Volatile var closed = false
        @Volatile var cancelled = false
        private lateinit var listener: WebSocketListener
        private lateinit var req: Request

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            this.req = request
            this.listener = listener
            onOpen(this)
            return this
        }

        fun sendTextFromServer(json: String) = listener.onMessage(this, json)
        fun sendPcmFromServer(bytes: ByteArray) = listener.onMessage(this, bytes.toByteString())
        fun serverClosing(code: Int = 1000, reason: String = "") = listener.onClosing(this, code, reason)
        fun serverClosed(code: Int = 1000, reason: String = "") = listener.onClosed(this, code, reason)
        fun serverFailure(t: Throwable = IOException("boom")) = listener.onFailure(this, t, null)

        override fun send(text: String): Boolean {
            val frame = JSONObject(text)
            sentFrames.add(frame)
            onClientFrame(this, frame)
            return true
        }

        override fun send(bytes: ByteString): Boolean = false
        override fun request(): Request = req
        override fun queueSize(): Long = 0L
        override fun close(code: Int, reason: String?): Boolean {
            closed = true
            return true
        }

        override fun cancel() {
            cancelled = true
        }
    }

    private class FakeAudioSink(
        private val advanceHeadOnWrite: Boolean = true,
        private val blockWrite: CountDownLatch? = null,
    ) : StreamAudioSink {
        val chunks = CopyOnWriteArrayList<ByteArray>()
        val playCount = AtomicInteger(0)
        val endOfStreamCount = AtomicInteger(0)
        val stopImmediateCount = AtomicInteger(0)
        val releaseCount = AtomicInteger(0)
        val releasedLatch = CountDownLatch(1)
        val headFrames = AtomicLong(0L)
        @Volatile var stopped = false

        override fun play() {
            playCount.incrementAndGet()
        }

        override fun write(bytes: ByteArray): Int {
            if (blockWrite != null) {
                try {
                    blockWrite.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    return 0
                }
            }
            if (stopped) return 0
            chunks.add(bytes.copyOf())
            if (advanceHeadOnWrite) {
                headFrames.addAndGet((bytes.size / 2).toLong())
            }
            return bytes.size
        }

        override val playbackHeadFrames: Long get() = headFrames.get()

        override fun endOfStream() {
            endOfStreamCount.incrementAndGet()
            // Mimic Android AudioTrack.stop() resetting playbackHeadPosition in MODE_STREAM.
            headFrames.set(0L)
        }

        override fun stopImmediate() {
            stopped = true
            stopImmediateCount.incrementAndGet()
            blockWrite?.countDown()
        }

        override fun release() {
            stopped = true
            releaseCount.incrementAndGet()
            releasedLatch.countDown()
        }
    }

    private class FakeFocusRequester : FocusRequester {
        val requests = AtomicInteger(0)
        val abandons = AtomicInteger(0)
        @Volatile var listener: ((Int) -> Unit)? = null

        override fun request(onChange: (Int) -> Unit) {
            requests.incrementAndGet()
            listener = onChange
        }

        override fun abandon() {
            abandons.incrementAndGet()
        }
    }

    @Test
    fun normalStreamPlaysOrderedPcmAcquiresAndReleasesFocusOnce() = runBlocking {
        val pcm1 = byteArrayOf(1, 2, 3, 4)
        val pcm2 = byteArrayOf(5, 6, 7, 8, 9, 10)
        val sink = FakeAudioSink()
        val focusReq = FakeFocusRequester()
        var createdRate = 0
        var createdChannels = 0
        val startedCalls = AtomicInteger(0)
        val startFrameCalls = AtomicInteger(0)

        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                // Duplicate start frame must not create a second sink or fire onStarted again.
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(pcm1)
                sock.sendPcmFromServer(pcm2)
                sock.sendTextFromServer("""{"type":"end"}""")
            }
        }

        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=abc",
            webSockets = fakeSocket,
            createSink = { rate, ch ->
                createdRate = rate
                createdChannels = ch
                sink
            },
            createFocus = { FocusHold(focusReq) },
        )

        assertTrue(
            stream.start(
                onStartFrame = { startFrameCalls.incrementAndGet() },
                onStarted = { startedCalls.incrementAndGet() },
            )
        )
        stream.feed("")
        stream.feed("Hello ")
        stream.feed("world.")
        stream.finish()
        // Feed and finish after finish are ignored.
        stream.feed("ignored")
        stream.finish()

        assertEquals(SpeakStreamResult.Played, stream.awaitResult())
        assertEquals(24000, createdRate)
        assertEquals(1, createdChannels)
        assertEquals(1, startFrameCalls.get())
        assertEquals(1, startedCalls.get())
        assertEquals(1, sink.playCount.get())
        assertEquals(1, sink.endOfStreamCount.get())
        assertEquals(1, sink.releaseCount.get())
        assertEquals(1, focusReq.requests.get())
        assertEquals(1, focusReq.abandons.get())
        assertEquals(2, sink.chunks.size)
        assertArrayEquals(pcm1, sink.chunks[0])
        assertArrayEquals(pcm2, sink.chunks[1])

        // Client sent exactly two text chunks and one done frame.
        assertEquals(3, fakeSocket.sentFrames.size)
        assertEquals("Hello ", fakeSocket.sentFrames[0].getString("text"))
        assertEquals("world.", fakeSocket.sentFrames[1].getString("text"))
        assertTrue(fakeSocket.sentFrames[2].getBoolean("done"))
    }

    @Test
    fun oddLengthPcmChunksAreReassembledIntoWholeFrames() = runBlocking {
        val sink = FakeAudioSink()
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(byteArrayOf(1, 2, 3))
                sock.sendPcmFromServer(byteArrayOf(4, 5))
                sock.sendPcmFromServer(byteArrayOf(6, 7, 8))
                sock.sendTextFromServer("""{"type":"end"}""")
            }
        }
        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=abc",
            webSockets = fakeSocket,
            createSink = { _, _ -> sink },
            createFocus = { FocusHold(FakeFocusRequester()) },
        )
        assertTrue(stream.start())
        stream.feed("hi")
        stream.finish()
        assertEquals(SpeakStreamResult.Played, stream.awaitResult())
        // Every write is frame-aligned; the bytes reach the sink in order.
        assertTrue(sink.chunks.all { it.size % 2 == 0 })
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), sink.chunks.flatMap { it.toList() }.toByteArray())
    }

    @Test
    fun fallbackFrameBeforePcmReturnsFallbackAndReleasesResources() = runBlocking {
        val sink = FakeAudioSink()
        val focusReq = FakeFocusRequester()
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"fallback","error":"tts unavailable"}""")
            }
        }

        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=abc",
            webSockets = fakeSocket,
            createSink = { _, _ -> sink },
            createFocus = { FocusHold(focusReq) },
        )
        assertTrue(stream.start())
        stream.feed("Hello.")
        stream.finish()

        assertEquals(SpeakStreamResult.Fallback, stream.awaitResult())
        assertEquals(0, sink.playCount.get())
        assertEquals(0, focusReq.requests.get())
        assertEquals(0, focusReq.abandons.get())
    }

    @Test
    fun authRejection4401BeforePcmReturnsFallback() = runBlocking {
        val focusReq = FakeFocusRequester()
        val fakeSocket = FakeSpeakSocket(onOpen = { sock ->
            sock.serverClosing(4401, "unauthorized")
        })

        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=bad",
            webSockets = fakeSocket,
            createSink = { _, _ -> FakeAudioSink() },
            createFocus = { FocusHold(focusReq) },
        )
        assertTrue(stream.start())
        assertEquals(SpeakStreamResult.Fallback, stream.awaitResult())
        assertTrue(stream.isAlreadyFallback)
        assertEquals(0, focusReq.requests.get())
    }

    @Test
    fun socketFailureBeforePcmReturnsFallback() = runBlocking {
        val fakeSocket = FakeSpeakSocket(onOpen = { sock ->
            sock.serverFailure(IOException("HTTP 404"))
        })
        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=t",
            webSockets = fakeSocket,
            createSink = { _, _ -> FakeAudioSink() },
            createFocus = { FocusHold(FakeFocusRequester()) },
        )
        assertTrue(stream.start())
        assertEquals(SpeakStreamResult.Fallback, stream.awaitResult())
    }

    @Test
    fun startFollowedByEndWithZeroPcmReturnsFallbackWithoutCreatingSinkOrFocus() = runBlocking {
        val sinkCreated = AtomicInteger(0)
        val focusCreated = AtomicInteger(0)
        val startFrameCalls = AtomicInteger(0)
        val startedCalls = AtomicInteger(0)
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendTextFromServer("""{"type":"end"}""")
            }
        }
        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=t",
            webSockets = fakeSocket,
            createSink = { _, _ ->
                sinkCreated.incrementAndGet()
                FakeAudioSink()
            },
            createFocus = {
                focusCreated.incrementAndGet()
                FocusHold(FakeFocusRequester())
            },
        )
        assertTrue(
            stream.start(
                onStartFrame = { startFrameCalls.incrementAndGet() },
                onStarted = { startedCalls.incrementAndGet() },
            )
        )
        stream.finish()

        assertEquals(SpeakStreamResult.Fallback, stream.awaitResult())
        assertEquals(0, sinkCreated.get())
        assertEquals(0, focusCreated.get())
        assertEquals(0, startFrameCalls.get())
        assertEquals(0, startedCalls.get())
    }

    @Test
    fun socketFailureAfterAudioStartedCountsAsInterrupted() = runBlocking {
        val sink = FakeAudioSink()
        val focusReq = FakeFocusRequester()
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(400))
                sock.serverFailure(IOException("connection reset"))
            }
        }
        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=t",
            webSockets = fakeSocket,
            createSink = { _, _ -> sink },
            createFocus = { FocusHold(focusReq) },
        )
        assertTrue(stream.start())
        stream.feed("Hello.")
        stream.finish()

        assertEquals(SpeakStreamResult.Interrupted, stream.awaitResult())
        assertEquals(1, sink.releaseCount.get())
        assertEquals(1, focusReq.abandons.get())
    }

    @Test
    fun stopSendsStopFrameCancelsSocketStopsSinkAndIsIdempotent() = runBlocking {
        val blockWrite = CountDownLatch(1)
        val startedLatch = CountDownLatch(1)
        val sink = FakeAudioSink(blockWrite = blockWrite)
        val focusReq = FakeFocusRequester()
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.has("text")) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(4000))
            }
        }

        val focusLostCalls = AtomicInteger(0)
        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=t",
            webSockets = fakeSocket,
            createSink = { _, _ -> sink },
            createFocus = { FocusHold(focusReq) },
        )
        assertTrue(
            stream.start(
                onStarted = { startedLatch.countDown() },
                onFocusLost = { focusLostCalls.incrementAndGet() },
            )
        )
        stream.feed("Hello.")
        assertTrue(startedLatch.await(3, TimeUnit.SECONDS))

        stream.stop()
        stream.stop() // repeated stop must be safe and clean up once

        assertEquals(SpeakStreamResult.Stopped, stream.awaitResult())
        assertTrue(sink.releasedLatch.await(3, TimeUnit.SECONDS))
        assertTrue(fakeSocket.cancelled)
        assertTrue(fakeSocket.sentFrames.any { it.optBoolean("stop", false) })
        assertEquals(1, sink.stopImmediateCount.get())
        assertEquals(1, sink.releaseCount.get())
        assertEquals(1, focusReq.abandons.get())
        assertEquals(0, focusLostCalls.get())
    }

    @Test
    fun losingAudioFocusStopsPlaybackInvokesOnFocusLostAndReleasesFocusOnce() = runBlocking {
        val startedLatch = CountDownLatch(1)
        val focusLostCalls = AtomicInteger(0)
        val sink = FakeAudioSink(advanceHeadOnWrite = false)
        val focusReq = FakeFocusRequester()
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.has("text")) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(400))
            }
        }

        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=t",
            webSockets = fakeSocket,
            createSink = { _, _ -> sink },
            createFocus = { FocusHold(focusReq) },
        )
        assertTrue(
            stream.start(
                onStarted = { startedLatch.countDown() },
                onFocusLost = { focusLostCalls.incrementAndGet() },
            )
        )
        stream.feed("Hello.")
        assertTrue(startedLatch.await(3, TimeUnit.SECONDS))

        focusReq.listener?.invoke(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)

        assertEquals(SpeakStreamResult.Stopped, stream.awaitResult())
        assertTrue(sink.releasedLatch.await(3, TimeUnit.SECONDS))
        assertEquals(1, focusLostCalls.get())
        assertEquals(1, focusReq.abandons.get())
        assertEquals(1, sink.releaseCount.get())
    }

    @Test
    fun drainCallsEndOfStreamAndWaitsRemainingAudioDurationPlusMargin() = runBlocking {
        // 16000 Hz mono: 16000 bytes = 8000 frames = 500 ms audio.
        // With 0 frames played before endOfStream(), wait = 500 + start margin (not a 2 s grace).
        val sink = FakeAudioSink(advanceHeadOnWrite = false)
        val focusReq = FakeFocusRequester()
        val fakeClock = AtomicLong(10_000L)
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":16000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(16_000))
                sock.sendTextFromServer("""{"type":"end"}""")
            }
        }

        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=t",
            webSockets = fakeSocket,
            createSink = { _, _ -> sink },
            createFocus = { FocusHold(focusReq) },
            sleepMs = { ms -> fakeClock.addAndGet(ms) },
            clockMs = { fakeClock.get() },
        )
        assertTrue(stream.start())
        stream.feed("Hi.")
        stream.finish()

        assertEquals(SpeakStreamResult.Played, stream.awaitResult())
        assertEquals(1, sink.endOfStreamCount.get())
        assertEquals(10_000L + 500L + SpeakStream.DRAIN_START_MARGIN_MS, fakeClock.get())
        assertEquals(1, sink.releaseCount.get())
        assertEquals(1, focusReq.abandons.get())
    }

    @Test
    fun drainMeasuresRemainingFramesBeforeEndOfStreamResetsPlaybackHead() = runBlocking {
        // 16000 Hz mono: 8000 written frames; 4800 already played -> 3200 remaining = 200 ms.
        // endOfStream() resets headFrames to 0, which must not inflate wait beyond 200 + margin.
        val sink = FakeAudioSink(advanceHeadOnWrite = false)
        sink.headFrames.set(4_800L)
        val fakeClock = AtomicLong(0L)
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":16000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(16_000)) // 8000 frames
                sock.sendTextFromServer("""{"type":"end"}""")
            }
        }

        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=t",
            webSockets = fakeSocket,
            createSink = { _, _ -> sink },
            createFocus = { FocusHold(FakeFocusRequester()) },
            sleepMs = { ms -> fakeClock.addAndGet(ms) },
            clockMs = { fakeClock.get() },
        )
        assertTrue(stream.start())
        stream.feed("Hi.")
        stream.finish()

        assertEquals(SpeakStreamResult.Played, stream.awaitResult())
        assertEquals(1, sink.endOfStreamCount.get())
        assertEquals(200L + SpeakStream.DRAIN_MARGIN_MS, fakeClock.get())
    }

    @Test
    fun stopDuringDrainReturnsStoppedPromptly() = runBlocking {
        val sink = FakeAudioSink(advanceHeadOnWrite = false)
        val focusReq = FakeFocusRequester()
        val drainEntered = CountDownLatch(1)
        val fakeClock = AtomicLong(0L)
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":16000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(32_000)) // 1000 ms queued
                sock.sendTextFromServer("""{"type":"end"}""")
            }
        }

        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=t",
            webSockets = fakeSocket,
            createSink = { _, _ -> sink },
            createFocus = { FocusHold(focusReq) },
            sleepMs = {
                drainEntered.countDown()
                Thread.sleep(5_000L)
            },
            clockMs = { fakeClock.get() },
        )
        assertTrue(stream.start())
        stream.feed("Hi.")
        stream.finish()

        assertTrue(drainEntered.await(3, TimeUnit.SECONDS))
        stream.stop()

        assertEquals(SpeakStreamResult.Stopped, stream.awaitResult())
        assertTrue(sink.releasedLatch.await(3, TimeUnit.SECONDS))
        assertEquals(1, sink.endOfStreamCount.get())
        assertEquals(1, sink.stopImmediateCount.get())
        assertEquals(1, focusReq.abandons.get())
    }

    @Test
    fun invalidUrlReturnsFalseAndFallback() = runBlocking {
        val stream = SpeakStream(
            url = "not a url",
            webSockets = FakeSpeakSocket(),
            createSink = { _, _ -> FakeAudioSink() },
            createFocus = { FocusHold(FakeFocusRequester()) },
        )
        assertFalse(stream.start())
        assertEquals(SpeakStreamResult.Fallback, stream.awaitResult())
    }

    @Test
    fun bufferSizeMatches200msOrMinBufferSizeAndIsFrameAligned() {
        assertEquals(9600, SpeakStream.bufferSizeBytes(24_000, 1, 2048))
        assertEquals(6400, SpeakStream.bufferSizeBytes(16_000, 1, 1024))
        assertEquals(12000, SpeakStream.bufferSizeBytes(16_000, 1, 12000))
        // Odd 200ms byte count rounds up to 2-byte frame boundary.
        assertEquals(3202, SpeakStream.bufferSizeBytes(8003, 1, 1024))
    }

    @Test
    fun cancellingAwaitResultStopsStream() = runBlocking {
        val startedLatch = CountDownLatch(1)
        val sink = FakeAudioSink(advanceHeadOnWrite = false)
        val focusReq = FakeFocusRequester()
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.has("text")) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(400))
            }
        }
        val focusLostCalls = AtomicInteger(0)
        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=t",
            webSockets = fakeSocket,
            createSink = { _, _ -> sink },
            createFocus = { FocusHold(focusReq) },
        )
        assertTrue(
            stream.start(
                onStarted = { startedLatch.countDown() },
                onFocusLost = { focusLostCalls.incrementAndGet() },
            )
        )
        stream.feed("Hello.")
        assertTrue(startedLatch.await(3, TimeUnit.SECONDS))

        val waiter = launch(start = CoroutineStart.UNDISPATCHED) { stream.awaitResult() }
        waiter.cancel()
        waiter.join()

        assertTrue(sink.releasedLatch.await(3, TimeUnit.SECONDS))
        assertEquals(1, focusReq.abandons.get())
        assertTrue(fakeSocket.cancelled)
        assertEquals(0, focusLostCalls.get())
    }

    @Test
    fun sessionBuffersEarlyDeltasFiltersDeviceBlockAndStreamsInOrder() = runBlocking {
        val releaseOpen = CompletableDeferred<Unit>()
        val openFinished = CountDownLatch(1)
        val sink = FakeAudioSink()
        val focusReq = FakeFocusRequester()
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(400))
                sock.sendTextFromServer("""{"type":"end"}""")
            }
        }
        val firstFeedCalls = AtomicInteger(0)

        val session = SpeakStreamSession(
            scope = this,
            open = {
                releaseOpen.await()
                SpeakStream(
                    url = "wss://example.com/api/audio/speak-stream?ticket=t",
                    webSockets = fakeSocket,
                    createSink = { _, _ -> sink },
                    createFocus = { FocusHold(focusReq) },
                ).also { openFinished.countDown() }
            },
            onFirstFeed = { firstFeedCalls.incrementAndGet() },
        )

        // Deltas arrive before open() completes: they must be buffered and flushed in order.
        session.onAccumulatedDelta("Setting ")
        session.onAccumulatedDelta("Setting a timer.\n```her")

        releaseOpen.complete(Unit)
        // Wait until openJob attaches the stream and flushes buffered chunks.
        assertTrue(openFinished.await(3, TimeUnit.SECONDS))
        while (!session.hasActiveStream()) {
            Thread.sleep(5)
        }

        // Device block completes and must never reach the socket.
        session.onAccumulatedDelta("Setting a timer.\n```hermes-device\n{\"actions\":[]}\n```")

        assertEquals(SpeakStreamResult.Played, session.finishAndAwait("Setting a timer."))
        assertEquals(1, firstFeedCalls.get())
        val fedText = fakeSocket.sentFrames
            .filter { it.has("text") }
            .joinToString("") { it.getString("text") }
        assertEquals("Setting a timer.\n", fedText)
    }

    @Test
    fun sessionFallsBackImmediatelyWhenOpenIsStillSlowAtFinish() = runBlocking {
        val openGate = CompletableDeferred<Unit>()
        val createdStream = FakeSpeakSocket()
        val session = SpeakStreamSession(
            scope = this,
            open = {
                openGate.await()
                SpeakStream(
                    url = "wss://example.com/api/audio/speak-stream?ticket=t",
                    webSockets = createdStream,
                    createSink = { _, _ -> FakeAudioSink() },
                    createFocus = { FocusHold(FakeFocusRequester()) },
                )
            },
        )
        session.onAccumulatedDelta("Hello.")
        assertFalse(session.hasActiveStream())
        assertEquals(SpeakStreamResult.Fallback, session.finishAndAwait("Hello."))
        assertTrue(createdStream.sentFrames.isEmpty())
    }

    @Test
    fun sessionSpeaksActionOnlyFallbackTextWhenNothingWasFed() = runBlocking {
        val sink = FakeAudioSink()
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(400))
                sock.sendTextFromServer("""{"type":"end"}""")
            }
        }
        val session = SpeakStreamSession(
            scope = this,
            open = {
                SpeakStream(
                    url = "wss://example.com/api/audio/speak-stream?ticket=t",
                    webSockets = fakeSocket,
                    createSink = { _, _ -> sink },
                    createFocus = { FocusHold(FakeFocusRequester()) },
                )
            },
        )
        while (!session.hasActiveStream()) {
            Thread.sleep(5)
        }
        // Reply consisted only of a hermes-device block, so SpeakableText suppressed everything.
        session.onAccumulatedDelta("```hermes-device\n{\"actions\":[]}\n```")

        assertEquals(SpeakStreamResult.Played, session.finishAndAwait("Done."))
        val fedText = fakeSocket.sentFrames
            .filter { it.has("text") }
            .joinToString("") { it.getString("text") }
        assertEquals("Done.", fedText)
    }

    @Test
    fun sessionStopPreventsLateOpenFromStartingPlayback() = runBlocking {
        val openGate = CompletableDeferred<Unit>()
        val fakeSocket = FakeSpeakSocket()
        val session = SpeakStreamSession(
            scope = this,
            open = {
                openGate.await()
                SpeakStream(
                    url = "wss://example.com/api/audio/speak-stream?ticket=t",
                    webSockets = fakeSocket,
                    createSink = { _, _ -> FakeAudioSink() },
                    createFocus = { FocusHold(FakeFocusRequester()) },
                )
            },
        )
        session.stop()
        openGate.complete(Unit)
        assertEquals(SpeakStreamResult.Stopped, session.finishAndAwait("Hello."))
        assertTrue(fakeSocket.sentFrames.isEmpty())
    }

    @Test
    fun sessionCallsOnFirstFeedBeforeSendingFirstTextFrameAndForwardsOnFocusLost() = runBlocking {
        val events = CopyOnWriteArrayList<String>()
        val startedLatch = CountDownLatch(1)
        val focusReq = FakeFocusRequester()
        val fakeSocket = FakeSpeakSocket { sock, frame ->
            if (frame.has("text")) {
                events.add("ws.send")
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(400))
            }
        }
        val focusLostCalls = AtomicInteger(0)
        val session = SpeakStreamSession(
            scope = this,
            open = {
                SpeakStream(
                    url = "wss://example.com/api/audio/speak-stream?ticket=t",
                    webSockets = fakeSocket,
                    createSink = { _, _ -> FakeAudioSink(advanceHeadOnWrite = false) },
                    createFocus = { FocusHold(focusReq) },
                )
            },
            onFirstFeed = { events.add("onFirstFeed") },
            onStartFrame = { events.add("onStartFrame") },
            onStarted = { startedLatch.countDown() },
            onFocusLost = { focusLostCalls.incrementAndGet() },
        )
        while (!session.hasActiveStream()) {
            Thread.sleep(5)
        }
        session.onAccumulatedDelta("Hello.")
        assertTrue(startedLatch.await(3, TimeUnit.SECONDS))

        assertEquals(listOf("onFirstFeed", "ws.send", "onStartFrame"), events)

        focusReq.listener?.invoke(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(SpeakStreamResult.Stopped, session.finishAndAwait("Hello."))
        assertEquals(1, focusLostCalls.get())
    }

    private fun streamWithClock(socket: FakeSpeakSocket, sink: FakeAudioSink, clock: AtomicLong) = SpeakStream(
        url = "wss://example.com/api/audio/speak-stream?ticket=t",
        webSockets = socket,
        createSink = { _, _ -> sink },
        createFocus = { FocusHold(FakeFocusRequester()) },
        sleepMs = { ms -> clock.addAndGet(ms) },
        clockMs = { clock.get() },
        stallTimeoutMs = 15_000L,
    )

    @Test
    fun serverSilentAfterDoneFallsBackAfterTheStallTimeout() = runBlocking {
        val clock = AtomicLong(1_000L)
        val socket = FakeSpeakSocket()
        val stream = streamWithClock(socket, FakeAudioSink(), clock)
        assertTrue(stream.start())
        stream.feed("Hello.")
        assertEquals("no timeout before finish", 1_000L, clock.get())
        stream.finish()
        assertEquals(SpeakStreamResult.Fallback, stream.awaitResult())
        assertEquals(16_000L, clock.get())
        assertTrue(stream.isAlreadyFallback)
        assertTrue(socket.closed)
    }

    @Test
    fun serverStallingAfterPcmDrainsItAndIsInterrupted() = runBlocking {
        val clock = AtomicLong(0L)
        val sink = FakeAudioSink()
        val socket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(400))
                sock.sendPcmFromServer(ByteArray(200))
            }
        }
        val stream = streamWithClock(socket, sink, clock)
        assertTrue(stream.start())
        stream.feed("Hello.")
        stream.finish()
        assertEquals(SpeakStreamResult.Interrupted, stream.awaitResult())
        assertFalse("must not be spoken again", stream.isAlreadyFallback)
        assertEquals(600, sink.chunks.sumOf { it.size })
        assertEquals(1, sink.endOfStreamCount.get())
        assertTrue(clock.get() >= 15_000L)
    }

    @Test
    fun framesAfterDoneRestartTheStallTimeout() = runBlocking {
        val clock = AtomicLong(0L)
        val sink = FakeAudioSink()
        val socket = FakeSpeakSocket()
        var sleeps = 0
        val stream = SpeakStream(
            url = "wss://example.com/api/audio/speak-stream?ticket=t",
            webSockets = socket,
            createSink = { _, _ -> sink },
            createFocus = { FocusHold(FakeFocusRequester()) },
            sleepMs = { ms ->
                // Only the watchdog sleeps here: the sink has always played everything.
                when (++sleeps) {
                    1 -> socket.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                    in 2..5 -> socket.sendPcmFromServer(ByteArray(100))
                    6 -> socket.sendTextFromServer("""{"type":"end"}""")
                }
                clock.addAndGet(minOf(ms, 10_000L))
            },
            clockMs = { clock.get() },
            stallTimeoutMs = 15_000L,
        )
        assertTrue(stream.start())
        stream.finish()
        assertEquals(SpeakStreamResult.Played, stream.awaitResult())
        assertEquals(400, sink.chunks.sumOf { it.size })
    }

    @Test
    fun socketClosedAfterPcmWithoutEndIsInterrupted() = runBlocking {
        val sink = FakeAudioSink()
        val socket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(400))
                sock.serverClosing(1011, "tts died")
                sock.serverClosed(1011, "tts died")
            }
        }
        val stream = streamWithClock(socket, sink, AtomicLong(0L))
        assertTrue(stream.start())
        stream.finish()
        assertEquals(SpeakStreamResult.Interrupted, stream.awaitResult())
        assertEquals(400, sink.chunks.sumOf { it.size })
    }

    @Test
    fun audioQueueIsBounded() = runBlocking {
        val gate = CountDownLatch(1)
        val sink = FakeAudioSink(blockWrite = gate)
        val socket = FakeSpeakSocket()
        val stream = streamWithClock(socket, sink, AtomicLong(0L))
        assertTrue(stream.start())
        socket.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
        val chunk = ByteArray(1024 * 1024)
        repeat(20) { socket.sendPcmFromServer(chunk) }
        assertTrue(socket.closed)
        gate.countDown()
        assertEquals(SpeakStreamResult.Interrupted, stream.awaitResult())
        // Up to the limit in the queue, plus the one chunk that is being written.
        val played = sink.chunks.sumOf { it.size.toLong() }
        assertTrue("$played", played in 1..SpeakStream.MAX_QUEUED_PCM_BYTES + chunk.size)
    }

    @Test
    fun sessionStillSpeaksTheFallbackTextWhenOnlyLineBreaksSurroundTheBlock() = runBlocking {
        val socket = FakeSpeakSocket { sock, frame ->
            if (frame.optBoolean("done", false)) {
                sock.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
                sock.sendPcmFromServer(ByteArray(400))
                sock.sendTextFromServer("""{"type":"end"}""")
            }
        }
        val session = SpeakStreamSession(
            scope = this,
            open = { streamWithClock(socket, FakeAudioSink(), AtomicLong(0L)) },
        )
        while (!session.hasActiveStream()) Thread.sleep(5)
        session.onAccumulatedDelta("```hermes-device\n{\"type\":\"cancel_reminders\"}\n```\n")
        assertEquals(SpeakStreamResult.Played, session.finishAndAwait("Done."))
        val fed = socket.sentFrames.filter { it.has("text") }.joinToString("") { it.getString("text") }
        assertEquals("Done.", fed.trim())
    }

    /** Every wait on this is bounded, so a missing callback fails instead of hanging. */
    private class IdleEvents {
        val log = CopyOnWriteArrayList<String>()

        fun awaitSize(size: Int) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (log.size < size && System.nanoTime() < deadline) Thread.sleep(2)
            assertTrue("expected $size events, got $log", log.size >= size)
        }
    }

    private fun idleStream(socket: FakeSpeakSocket, sink: FakeAudioSink, focus: FakeFocusRequester) = SpeakStream(
        url = "wss://example.com/api/audio/speak-stream?ticket=t",
        webSockets = socket,
        createSink = { _, _ -> sink },
        createFocus = { FocusHold(focus) },
        idlePollMs = 10L,
    )

    private fun SpeakStream.startLogging(events: IdleEvents) = start(
        onStarted = { events.log.add("started") },
        onFocusLost = { events.log.add("lost") },
        onAudioIdle = { events.log.add("idle") },
        onAudioActive = { events.log.add("active") },
    )

    @Test
    fun focusIsReleasedWhileTheStreamIsSilentAndTakenAgainForTheNextAudio() = runBlocking {
        val sink = FakeAudioSink(advanceHeadOnWrite = false)
        val focus = FakeFocusRequester()
        val socket = FakeSpeakSocket()
        val events = IdleEvents()
        val stream = idleStream(socket, sink, focus)
        assertTrue(stream.startLogging(events))
        socket.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
        socket.sendPcmFromServer(ByteArray(400))
        events.awaitSize(1)

        sink.headFrames.set(199L)
        Thread.sleep(60)
        assertEquals("still playing", listOf("started"), events.log)
        assertEquals(0, focus.abandons.get())

        sink.headFrames.set(200L)
        events.awaitSize(2)
        assertEquals(1, focus.abandons.get())
        Thread.sleep(60)
        assertEquals("once per idle stretch", listOf("started", "idle"), events.log)

        socket.sendPcmFromServer(ByteArray(200))
        events.awaitSize(3)
        assertEquals(2, focus.requests.get())
        assertEquals(1, focus.abandons.get())

        sink.headFrames.set(300L)
        events.awaitSize(4)
        assertEquals(2, focus.abandons.get())

        socket.sendTextFromServer("""{"type":"end"}""")
        assertEquals(SpeakStreamResult.Played, stream.awaitResult())
        assertEquals(listOf("started", "idle", "active", "idle"), events.log)
        assertEquals(600, sink.chunks.sumOf { it.size })
        assertEquals(1, sink.playCount.get())
        assertEquals(2, focus.abandons.get())
        Thread.sleep(60)
        assertEquals("nothing after the end", 4, events.log.size)
    }

    @Test
    fun stoppingWhileIdleFiresNoFurtherCallbacks() = runBlocking {
        val sink = FakeAudioSink()
        val focus = FakeFocusRequester()
        val socket = FakeSpeakSocket()
        val events = IdleEvents()
        val stream = idleStream(socket, sink, focus)
        assertTrue(stream.startLogging(events))
        socket.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
        socket.sendPcmFromServer(ByteArray(400))
        events.awaitSize(2)

        stream.stop()
        socket.sendPcmFromServer(ByteArray(400))
        assertEquals(SpeakStreamResult.Stopped, stream.awaitResult())
        assertTrue(sink.releasedLatch.await(3, TimeUnit.SECONDS))
        Thread.sleep(60)
        assertEquals(listOf("started", "idle"), events.log)
        assertEquals(1, focus.requests.get())
        assertEquals(1, focus.abandons.get())
    }

    @Test
    fun stoppingWhilePlayingNeverReportsIdle() = runBlocking {
        val sink = FakeAudioSink(advanceHeadOnWrite = false)
        val focus = FakeFocusRequester()
        val socket = FakeSpeakSocket()
        val events = IdleEvents()
        val stream = idleStream(socket, sink, focus)
        assertTrue(stream.startLogging(events))
        socket.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
        socket.sendPcmFromServer(ByteArray(400))
        events.awaitSize(1)
        stream.stop()
        sink.headFrames.set(200L)
        assertTrue(sink.releasedLatch.await(3, TimeUnit.SECONDS))
        Thread.sleep(60)
        assertEquals(listOf("started"), events.log)
        assertEquals(1, focus.abandons.get())
    }

    @Test
    fun losingTheFocusTakenAfterAnIdleStretchStopsTheStream() = runBlocking {
        val focus = FakeFocusRequester()
        val socket = FakeSpeakSocket()
        val events = IdleEvents()
        val sink = FakeAudioSink(advanceHeadOnWrite = false)
        val stream = idleStream(socket, sink, focus)
        assertTrue(stream.startLogging(events))
        socket.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
        socket.sendPcmFromServer(ByteArray(400))
        events.awaitSize(1)
        sink.headFrames.set(200L)
        events.awaitSize(2)
        socket.sendPcmFromServer(ByteArray(400))
        events.awaitSize(3)
        focus.listener?.invoke(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(SpeakStreamResult.Stopped, stream.awaitResult())
        assertEquals(listOf("started", "idle", "active", "lost"), events.log)
    }

    @Test
    fun sessionForwardsTheIdleCallbacks() = runBlocking {
        val socket = FakeSpeakSocket()
        val events = IdleEvents()
        val session = SpeakStreamSession(
            scope = this,
            open = { idleStream(socket, FakeAudioSink(), FakeFocusRequester()) },
            onAudioIdle = { events.log.add("idle") },
            onAudioActive = { events.log.add("active") },
        )
        while (!session.hasActiveStream()) Thread.sleep(5)
        socket.sendTextFromServer("""{"type":"start","sample_rate":24000,"channels":1}""")
        socket.sendPcmFromServer(ByteArray(400))
        events.awaitSize(1)
        socket.sendPcmFromServer(ByteArray(400))
        events.awaitSize(2)
        assertEquals(listOf("idle", "active"), events.log.take(2))
        session.stop()
    }
}
