package com.hermesvoice

/**
 * The frames of one barge-in recording: waits for [detector] to report speech, then follows that
 * utterance to its end. Pure, so [BargeInRecorder] is left with the microphone only.
 */
internal class BargeInCapture(
    private val detector: BargeInDetector = BargeInDetector(),
    private val silenceToStopMs: Long = VoiceRecorder.SILENCE_TO_STOP_MS,
    private val maxUtteranceMs: Long = 15_000L,
) {
    enum class Step {
        /** No speech so far. */
        WAITING,

        /** This frame completed the detection; returned once. */
        TRIGGERED,

        /** The utterance goes on. */
        RECORDING,

        /** The utterance is over, see [utterance]. */
        DONE,
    }

    private val level = AdaptiveSpeechLevel()
    private var endpointer: VoiceEndpointer? = null

    /** While waiting only the latest [MAX_WAITING_FRAMES]: a long reply must not pile up audio. */
    private val frames = ArrayList<ShortArray>()
    private var droppedFrames = 0

    /** Index in [frames] of the first frame of speech; may be negative after a very long run. */
    private var speechStart = 0
    private var endedOnSilence = false

    fun onFrame(frame: ShortArray): Step {
        frames.add(frame)
        val current = endpointer
        if (current != null) {
            if (current.onFrame(frame) == VoiceEndpointer.Decision.CONTINUE) return Step.RECORDING
            endedOnSilence = !current.endedAtMaxDuration
            return Step.DONE
        }
        if (detector.onFrame(VoiceEndpointer.computeRms(frame)) == BargeInDetector.State.TRIGGERED) {
            followUtterance()
            return Step.TRIGGERED
        }
        if (frames.size > MAX_WAITING_FRAMES) {
            frames.removeAt(0)
            droppedFrames++
        }
        return Step.WAITING
    }

    /**
     * The utterance so far, from the usual pre-roll before its first frame; before the detection it
     * is empty. [remainder] is the incomplete last frame. The end is only trimmed after silence.
     */
    fun utterance(remainder: ShortArray? = null): ShortArray {
        if (endpointer == null) return ShortArray(0)
        val all = if (remainder == null || remainder.isEmpty()) frames else frames + remainder
        return PcmTrim.flatten(
            PcmTrim.trimFrames(
                all,
                thresholdRms = level.releaseThresholdRms,
                // PcmTrim counts back from the frame in which an endpointer reports speech.
                speechDetectedIndex = speechStart + PcmTrim.DETECTION_FRAMES,
                endedOnSilence = endedOnSilence,
            ),
        )
    }

    private fun followUtterance() {
        speechStart = checkNotNull(detector.speechStartFrame) - droppedFrames
        // Without a known floor the endpointer would take the speech itself for noise. The level
        // needs two frames; it starts at the floor that belongs to the threshold just crossed.
        repeat(2) { level.observe(detector.thresholdRms / FLOOR_FACTOR) }
        val recordedMs = (frames.size - speechStart.coerceAtLeast(0)) * FRAME_MS
        endpointer = VoiceEndpointer(
            frameMs = FRAME_MS,
            silenceToStopMs = silenceToStopMs,
            maxDurationMs = maxUtteranceMs - recordedMs,
            adaptiveLevel = level,
            speechAlreadyDetected = true,
        )
    }

    private companion object {
        const val FRAME_MS = 100L
        const val FLOOR_FACTOR = 3.0

        /** The pre-roll plus a run of up to 1.5 s before the detection. */
        const val MAX_WAITING_FRAMES = 20
    }
}
