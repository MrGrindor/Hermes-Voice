package com.hermesvoice

/**
 * Cuts the microphone's 100 ms frames into utterances for [WakeWordMatcher], with the same
 * end-pointing and trimming as [VoiceRecorder], which recorded the enrolled samples. Pure.
 */
internal class WakeWordCapture {
    private val frames = ArrayList<ShortArray>()
    private lateinit var level: AdaptiveSpeechLevel
    private lateinit var endpointer: VoiceEndpointer

    init {
        startPass()
    }

    /** Returns the utterance that [frame] completed, or null. The next frame then starts a new pass. */
    fun onFrame(frame: ShortArray): ShortArray? {
        frames.add(frame)
        return when (endpointer.onFrame(frame)) {
            VoiceEndpointer.Decision.CONTINUE -> null
            VoiceEndpointer.Decision.DONE -> utterance().also { startPass() }
            VoiceEndpointer.Decision.NO_SPEECH_TIMEOUT -> {
                // A word that is just beginning must not be cut in two by the timeout.
                val tail = frames.takeLast(CARRIED_FRAMES)
                startPass()
                for (carried in tail) {
                    frames.add(carried)
                    endpointer.onFrame(carried)
                }
                null
            }
        }
    }

    private fun startPass() {
        frames.clear()
        level = AdaptiveSpeechLevel()
        endpointer = VoiceEndpointer(
            adaptiveLevel = level,
            silenceToStopMs = VoiceRecorder.SILENCE_TO_STOP_MS,
        )
    }

    private fun utterance(): ShortArray = PcmTrim.flatten(
        PcmTrim.trimFrames(
            frames,
            thresholdRms = level.releaseThresholdRms,
            speechDetectedIndex = endpointer.speechDetectedAtIndex,
            endedOnSilence = !endpointer.endedAtMaxDuration,
        ),
    )

    private companion object {
        const val CARRIED_FRAMES = 5
    }
}
