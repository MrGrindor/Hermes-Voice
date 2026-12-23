package com.hermesvoice

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay

/**
 * The reply as it streams in, shown at a bounded rate: copying and drawing the whole text for every
 * token would cost quadratic time. [append] may be called from any thread.
 */
internal class StreamedText(private val showIntervalMs: Long = 50L) {
    private val text = StringBuilder()
    private val appended = Channel<Unit>(Channel.CONFLATED)
    private var shownLength = 0

    /** Adds [chunk]; whatever goes beyond [MAX_CHARS] in total is ignored. */
    fun append(chunk: String) {
        if (chunk.isEmpty()) return
        synchronized(text) {
            val room = MAX_CHARS - text.length
            if (room <= 0) return
            text.append(chunk, 0, minOf(room, chunk.length))
        }
        appended.trySend(Unit)
    }

    /** Separates two segments of the reply (e.g. around a tool call) that have no space between them. */
    fun segmentBreak() {
        val needed = synchronized(text) { text.isNotEmpty() && !text.last().isWhitespace() }
        if (needed) append(" ")
    }

    /** Passes the text so far to [show] whenever it has grown, once per interval, until cancelled. */
    suspend fun showWhileStreaming(show: (String) -> Unit) {
        for (signal in appended) {
            showNew(show)
            delay(showIntervalMs)
        }
    }

    /** Shows what the last interval still held back. Not to be called during [showWhileStreaming]. */
    fun showNew(show: (String) -> Unit) {
        val current = synchronized(text) {
            if (text.length == shownLength) return
            text.toString()
        }
        shownLength = current.length
        show(current)
    }

    override fun toString(): String = synchronized(text) { text.toString() }

    companion object {
        const val MAX_CHARS = 200_000
    }
}
