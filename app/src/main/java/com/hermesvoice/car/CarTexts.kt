package com.hermesvoice.car

import com.hermesvoice.ActionResult

/** Pure text helpers for the car screen (no Android dependencies, unit-tested). */
object CarTexts {
    /** Max chars per row text line on the car screen. */
    const val LINE_MAX = 78

    /** Max text lines per Row: PaneTemplate rows allow up to two addText() lines. */
    const val ROW_LINES_MAX = 2

    private val WHITESPACE = Regex("\\s+")

    internal fun collapse(text: String): String =
        text.trim().replace(WHITESPACE, " ")

    fun fit(text: String, max: Int = 80): String {
        if (max <= 0) return ""
        val collapsed = collapse(text)
        if (collapsed.length <= max) return collapsed
        val prefix = collapsed.substring(0, codePointSafeEnd(collapsed, max - 1)).trimEnd()
        return "$prefix…"
    }

    /** The phone-action line of a turn; only actions that really happened get a check mark. */
    fun actionSummary(results: List<ActionResult>): String =
        results.joinToString(" · ") { if (it.done) "✓ ${it.text}" else it.text }

    /**
     * Splits [text] into at most [maxLines] lines of at most [maxChars] chars each. Lines break on
     * the last space that keeps the line within [maxChars] (or hard at [maxChars] for a single
     * long word, never inside a surrogate pair); the last line is [fit] with an ellipsis if text
     * remains.
     */
    fun lines(text: String, maxChars: Int = LINE_MAX, maxLines: Int = ROW_LINES_MAX): List<String> {
        if (maxChars <= 0 || maxLines <= 0) return emptyList()
        var rest = collapse(text)
        val out = ArrayList<String>()
        while (rest.isNotEmpty() && out.size < maxLines - 1 && rest.length > maxChars) {
            val maxEnd = codePointSafeEnd(rest, maxChars)
            if (maxEnd == 0) break // not even one code point fits; fit() handles it below
            // A space right after the limit still means the first maxEnd chars are whole words.
            val spaceIdx = rest.lastIndexOf(' ', startIndex = maxEnd)
            val splitAt = if (spaceIdx > 0) spaceIdx else maxEnd
            val line = rest.substring(0, splitAt).trimEnd()
            if (line.isNotEmpty()) out.add(line)
            rest = rest.substring(splitAt).trimStart()
        }
        if (rest.isNotEmpty()) out.add(fit(rest, maxChars))
        return out
    }

    /**
     * The last [maxLines] lines of a growing [text], for live captions. Lines are filled from the
     * start of the text, so a line keeps its words while the captions scroll up line by line.
     */
    fun lastLines(text: String, maxChars: Int = LINE_MAX, maxLines: Int = ROW_LINES_MAX): List<String> =
        lines(text, maxChars, Int.MAX_VALUE).takeLast(maxOf(maxLines, 0))

    /**
     * The part of [text] (whitespace-collapsed) already spoken at [positionMs] of [durationMs]
     * playback: a proportional share of the characters, snapped back to the last word boundary.
     * A single word longer than the share is cut at the share (never inside a surrogate pair).
     */
    fun spokenPrefix(text: String, positionMs: Int, durationMs: Int): String {
        if (positionMs <= 0 || durationMs <= 0) return ""
        val collapsed = collapse(text)
        if (positionMs >= durationMs) return collapsed
        var end = (collapsed.length.toLong() * positionMs / durationMs).toInt()
        if (end > 0 && end < collapsed.length &&
            Character.isLowSurrogate(collapsed[end]) && Character.isHighSurrogate(collapsed[end - 1])
        ) {
            end -= 1
        }
        if (end <= 0) return ""
        if (end >= collapsed.length || collapsed[end] == ' ') {
            return collapsed.substring(0, end).trimEnd()
        }
        val spaceIdx = collapsed.lastIndexOf(' ', startIndex = end - 1)
        return if (spaceIdx > 0) {
            collapsed.substring(0, spaceIdx).trimEnd()
        } else {
            collapsed.substring(0, end)
        }
    }

    /** Largest end index <= [limit] in [s] that does not split a surrogate pair. */
    private fun codePointSafeEnd(s: String, limit: Int): Int {
        var end = 0
        while (end < s.length) {
            val count = Character.charCount(s.codePointAt(end))
            if (end + count > limit) break
            end += count
        }
        return end
    }
}
