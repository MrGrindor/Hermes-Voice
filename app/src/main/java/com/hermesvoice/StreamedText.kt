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

    fun append(chunk: String) {
        if (chunk.isEmpty()) return
        synchronized(text) { text.append(chunk) }
        appended.trySend(Unit)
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
}
