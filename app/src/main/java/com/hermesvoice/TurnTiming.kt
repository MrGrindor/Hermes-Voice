package com.hermesvoice

/** The moments of a spoken turn that [TurnTiming] measures between. */
internal enum class TurnMark {
    Started,
    Recorded,
    Transcribed,
    TurnRequested,
    Connected,
    Replied,
    SpeakRequested,
    SpeechFetched,
    PlaybackStarted,
}

/** Stage durations of one spoken turn for the log: numbers only, never what was said. */
internal class TurnTiming(private val clock: () -> Long) {
    private val marks = LongArray(TurnMark.entries.size) { NOT_REACHED }
    private var reported = false

    init {
        mark(TurnMark.Started)
    }

    @Synchronized
    fun mark(mark: TurnMark) {
        marks[mark.ordinal] = clock()
    }

    /** The log line, or null when this turn already has one (logged when its playback started). */
    @Synchronized
    fun reportOnce(): String? {
        if (reported) return null
        reported = true
        if (marks[TurnMark.PlaybackStarted.ordinal] == NOT_REACHED) {
            return line(total = clock() - marks[TurnMark.Started.ordinal])
        }
        return line(total = between(TurnMark.Started, TurnMark.PlaybackStarted))
    }

    private fun line(total: Long): String =
        "turn timing: rec=${between(TurnMark.Started, TurnMark.Recorded)}" +
            " stt=${between(TurnMark.Recorded, TurnMark.Transcribed)}" +
            " ws=${between(TurnMark.TurnRequested, TurnMark.Connected)}" +
            " agent=${between(TurnMark.Connected, TurnMark.Replied)}" +
            " tts=${between(TurnMark.SpeakRequested, TurnMark.SpeechFetched)}" +
            " play=${between(TurnMark.SpeechFetched, TurnMark.PlaybackStarted)}" +
            " total=$total"

    private fun between(from: TurnMark, to: TurnMark): Long {
        val start = marks[from.ordinal]
        val end = marks[to.ordinal]
        return if (start == NOT_REACHED || end == NOT_REACHED) NOT_REACHED else end - start
    }

    private companion object {
        const val NOT_REACHED = -1L
    }
}
