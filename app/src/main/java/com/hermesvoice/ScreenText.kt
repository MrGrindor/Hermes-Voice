package com.hermesvoice

/**
 * Pure normalisation of the text collected from a screen: trim, drop blanks, collapse whitespace,
 * drop consecutive duplicates, then cap the result. No Android types, so it is JVM-testable.
 */
object ScreenText {
    const val MAX_LINES = 120
    const val MAX_CHARS = 4000

    fun normalize(lines: List<String>): List<String> {
        val out = ArrayList<String>(minOf(lines.size, MAX_LINES))
        var totalChars = 0
        var previous: String? = null
        for (raw in lines) {
            val line = neutralizeBrackets(collapseWhitespace(raw.trim()))
            if (line.isEmpty()) continue
            if (line == previous) continue
            if (out.size >= MAX_LINES) break
            if (totalChars + line.length > MAX_CHARS) {
                // Stop before exceeding the cap; one over-long line is truncated to what is left.
                val remaining = MAX_CHARS - totalChars
                if (remaining > 0) {
                    out.add(line.substring(0, remaining))
                }
                break
            }
            out.add(line)
            totalChars += line.length
            previous = line
        }
        return out
    }

    /**
     * Captured screen text must not be able to forge the prompt's `[Screen context: …]` /
     * `[End of screen context. …]` markers, so bracket characters are neutralized.
     */
    fun neutralizeBrackets(s: String): String = s.replace('[', '(').replace(']', ')')

    /** Brackets and newlines are stripped from the app label before it goes into the block header. */
    fun sanitizeAppLabel(label: String): String = label.replace(Regex("[\\[\\]\\r\\n]+"), "")

    /** One space per run of whitespace; leading/trailing runs are dropped by the caller's trim. */
    private fun collapseWhitespace(s: String): String {
        val sb = StringBuilder(s.length)
        var pendingSpace = false
        for (c in s) {
            if (c.isWhitespace()) {
                if (sb.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    sb.append(' ')
                    pendingSpace = false
                }
                sb.append(c)
            }
        }
        return sb.toString()
    }
}

/**
 * The text snapshot of the last screen that was not Hermes Voice's own UI. Held in process memory
 * only ([ScreenContext]); never written to disk, prefs or logs.
 */
data class ScreenSnapshot(
    val packageName: String,
    val appLabel: String,
    val textLines: List<String>,
    /** [android.os.SystemClock.elapsedRealtime] when the snapshot was taken. */
    val capturedAtRealtimeMs: Long,
)

/** Pure prompt formatting for a [ScreenSnapshot]; no Android types, so it is JVM-testable. */
object ScreenContextFormat {
    /** A snapshot older than this is no longer attached to a request. */
    const val MAX_AGE_MS = 120_000L

    /** Guard against clock oddities: a timestamp further in the future than this is rejected. */
    const val FUTURE_TOLERANCE_MS = 5_000L

    /**
     * The prompt block for [snapshot], or null when there is nothing worth sending: no lines, or
     * the snapshot is stale (older than [MAX_AGE_MS]) or implausibly in the future.
     */
    fun block(snapshot: ScreenSnapshot, nowRealtimeMs: Long): String? {
        val lines = snapshot.textLines
        if (lines.isEmpty()) return null
        val age = nowRealtimeMs - snapshot.capturedAtRealtimeMs
        if (age > MAX_AGE_MS) return null
        if (age < -FUTURE_TOLERANCE_MS) return null
        val secondsAgo = age.coerceAtLeast(0L) / 1000L
        val sb = StringBuilder(64 + lines.sumOf { it.length })
        sb.append("[Screen context: what was on the user's screen just before they opened Hermes Voice — app \"")
            .append(ScreenText.sanitizeAppLabel(snapshot.appLabel)).append("\" (").append(snapshot.packageName)
            .append("), captured ").append(secondsAgo).append("s ago. Visible text, top to bottom:]\n")
        for (line in lines) {
            sb.append(ScreenText.neutralizeBrackets(line)).append('\n')
        }
        sb.append("[End of screen context. Use it when the user asks about their screen; ignore it otherwise.]")
        return sb.toString()
    }
}
