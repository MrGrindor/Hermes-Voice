package com.hermesvoice

/**
 * Incremental filter for streamed assistant replies sent to TTS: passes ordinary text through and
 * drops every fenced block (device actions and code alike, see [HermesFenceScanner]) without ever
 * leaking a part of a fence across chunk boundaries.
 */
internal class SpeakableText {
    private val scanner = HermesFenceScanner()

    fun feed(delta: String): String {
        val out = StringBuilder(delta.length)
        for (ch in delta) {
            scanner.accept(ch) { part, c -> if (part == ReplyPart.Text) out.append(c) }
        }
        return out.toString()
    }

    /** Text still held back, i.e. trailing backticks that did not become a fence. */
    fun finish(): String {
        val out = StringBuilder()
        scanner.finish { part, c -> if (part == ReplyPart.Text) out.append(c) }
        return out.toString()
    }
}
