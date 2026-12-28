package com.hermesvoice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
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

class TranscribeStreamTest {

    private class FakeSocket(
        private val autoOpen: Boolean = true,
        private val failNew: Throwable? = null,
    ) : WebSocket.Factory, WebSocket {
        val sentText = CopyOnWriteArrayList<String>()
        val sentBinary = CopyOnWriteArrayList<ByteArray>()
        @Volatile var cancelled = false
        private var listener: WebSocketListener? = null
        private var request: Request? = null

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            failNew?.let { throw it }
            this.request = request
            this.listener = listener
            if (autoOpen) open()
            return this
        }

        fun open() {
            val req = request ?: return
            listener?.onOpen(
                this,
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                    .code(101).message("Switching Protocols").build(),
            )
        }

        fun message(text: String) = listener?.onMessage(this, text)
        fun serverClosed() {
            listener?.onClosed(this, 1000, "")
        }

        override fun send(text: String): Boolean {
            sentText.add(text)
            return true
        }

        override fun send(bytes: ByteString): Boolean {
            sentBinary.add(bytes.toByteArray())
            return true
        }

        override fun request(): Request = request ?: error("not opened")
        override fun queueSize(): Long = 0L
        override fun close(code: Int, reason: String?): Boolean = true
        override fun cancel() {
            cancelled = true
        }
    }

    private suspend fun awaitSent(fake: FakeSocket, predicate: (List<String>) -> Boolean) {
        withTimeout(1_000) {
            while (!predicate(fake.sentText)) delay(5)
        }
    }

    @Test
    fun sendsStartFrameBufferedAudioThenEosAndReturnsFinal() = runBlocking {
        val fake = FakeSocket(autoOpen = false)
        val stream = TranscribeStream("wss://example/api/audio/transcribe-stream?ticket=t", fake)
        assertTrue(stream.start())
        val first = byteArrayOf(1, 2, 3, 4)
        stream.feed(first)
        fake.open()
        assertEquals(16000, JSONObject(fake.sentText.single()).getInt("sample_rate"))
        assertArrayEquals(first, fake.sentBinary.single())

        val second = byteArrayOf(5, 6, 7, 8)
        stream.feed(second)
        assertArrayEquals(second, fake.sentBinary.last())

        val outcome = CompletableDeferred<TranscribeOutcome>()
        launch { outcome.complete(stream.finish()) }
        awaitSent(fake) { frames -> frames.any { JSONObject(it).optBoolean("eos") } }
        fake.message(JSONObject().put("type", "final").put("transcript", "hello world").toString())
        assertEquals(TranscribeOutcome.Transcript("hello world"), withTimeout(1_000) { outcome.await() })
        assertEquals(2, fake.sentBinary.size)
    }

    @Test
    fun finalAlreadyReceivedIsUsedByFinish() = runBlocking {
        val fake = FakeSocket()
        val stream = TranscribeStream("wss://example/x", fake)
        assertTrue(stream.start())
        fake.message(JSONObject().put("type", "partial").put("text", "hel").toString())
        fake.message(JSONObject().put("type", "final").put("transcript", "hello").toString())
        assertEquals(TranscribeOutcome.Transcript("hello"), withTimeout(1_000) { stream.finish() })
    }

    @Test
    fun serverErrorFallsBack() = runBlocking {
        val fake = FakeSocket()
        val stream = TranscribeStream("wss://example/x", fake)
        assertTrue(stream.start())
        fake.message(JSONObject().put("type", "error").put("message", "no live STT").toString())
        assertEquals(TranscribeOutcome.Unavailable, withTimeout(1_000) { stream.finish() })
    }

    @Test
    fun closeWithoutFinalFallsBack() = runBlocking {
        val fake = FakeSocket()
        val stream = TranscribeStream("wss://example/x", fake)
        assertTrue(stream.start())
        fake.serverClosed()
        assertEquals(TranscribeOutcome.Unavailable, withTimeout(1_000) { stream.finish() })
    }

    @Test
    fun deeplyNestedFrameIsIgnoredAndStreamStillWorks() = runBlocking {
        val fake = FakeSocket()
        val stream = TranscribeStream("wss://example/x", fake)
        assertTrue(stream.start())
        // Deeply nested JSON overflows the recursive parser (StackOverflowError); the
        // frame must be ignored, never crash the listener.
        fake.message("[".repeat(100_000) + "]".repeat(100_000))
        fake.message("{\"a\":" + "{\"b\":".repeat(50_000) + "1" + "}".repeat(50_000) + "}")
        fake.message("this is not json")
        // The stream is still alive and a later final transcript still arrives.
        fake.message(JSONObject().put("type", "final").put("transcript", "still alive").toString())
        assertEquals(TranscribeOutcome.Transcript("still alive"), withTimeout(1_000) { stream.finish() })
    }

    @Test
    fun deeplyNestedFrameThenNoFinalFallsBack() = runBlocking {
        val fake = FakeSocket()
        val stream = TranscribeStream("wss://example/x", fake, openTimeoutMs = 50L, finalTimeoutMs = 50L)
        assertTrue(stream.start())
        fake.message("[".repeat(100_000) + "]".repeat(100_000))
        fake.message("{\"a\":" + "{\"b\":".repeat(50_000) + "1" + "}".repeat(50_000) + "}")
        assertEquals(TranscribeOutcome.Unavailable, withTimeout(1_000) { stream.finish() })
    }

    @Test
    fun openFailureReturnsNull() {
        val stream = TranscribeStream("wss://example/x", FakeSocket(failNew = IOException("no route")))
        assertFalse(stream.start())
    }

    @Test
    fun missingFinalTimesOutAndCancels() = runBlocking {
        val fake = FakeSocket()
        val stream = TranscribeStream(
            "wss://example/x", fake, openTimeoutMs = 50L, finalTimeoutMs = 50L,
        )
        assertTrue(stream.start())
        assertEquals(TranscribeOutcome.Unavailable, stream.finish())
        assertTrue(fake.cancelled)
    }

    @Test
    fun coordinatorBuffersUntilStreamOpens() = runBlocking {
        val fake = FakeSocket(autoOpen = true)
        val openGate = CompletableDeferred<Unit>()
        val waitingForOpen = CompletableDeferred<Unit>()
        val stt = StreamingStt(this) {
            waitingForOpen.complete(Unit)
            openGate.await()
            TranscribeStream("wss://example/x", fake).also { it.start() }
        }
        stt.start()
        val buffered = byteArrayOf(9, 8, 7, 6)
        stt.feed(buffered)
        withTimeout(1_000) { waitingForOpen.await() }
        openGate.complete(Unit)
        val outcome = async { stt.finish() }
        awaitSent(fake) { frames -> frames.any { JSONObject(it).optBoolean("eos") } }
        assertArrayEquals(buffered, fake.sentBinary.first())
        fake.message(JSONObject().put("type", "final").put("transcript", "ok").toString())
        assertEquals(TranscribeOutcome.Transcript("ok"), withTimeout(1_000) { outcome.await() })
        stt.cancel()
    }

    @Test
    fun coordinatorOpenFailureFallsBack() = runBlocking {
        val stt = StreamingStt(this) { null }
        stt.start()
        stt.feed(byteArrayOf(1, 2))
        assertEquals(TranscribeOutcome.Unavailable, stt.finish())
        stt.cancel()
    }

    @Test
    fun encodePcm16LeIsLittleEndian() {
        val bytes = VoiceRecorder.encodePcm16Le(shortArrayOf(1, -1, 0x0102))
        assertArrayEquals(
            byteArrayOf(1, 0, -1, -1, 2, 1),
            bytes,
        )
    }

    @Test
    fun ticketedWsUrlPreservesExistingQuery() {
        assertEquals(
            "wss://example/api/audio/transcribe-stream?purpose=conversation&ticket=t",
            HermesClient.ticketedWsUrl(
                "wss://example",
                "/api/audio/transcribe-stream?purpose=conversation",
                "t",
            ),
        )
    }
}
