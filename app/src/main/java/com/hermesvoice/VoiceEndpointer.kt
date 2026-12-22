package com.hermesvoice

import kotlin.math.sqrt

class VoiceEndpointer(
    val frameMs: Long = 100L,
    val speechThresholdRms: Double = 800.0,
    val silenceToStopMs: Long = 1200L,
    val minSpeechMs: Long = 300L,
    val noSpeechTimeoutMs: Long = 6000L,
    val maxDurationMs: Long = 15000L,
) {
    enum class Decision {
        CONTINUE,
        DONE,
        NO_SPEECH_TIMEOUT,
    }

    var elapsedMs: Long = 0L
        private set

    var speechDetected: Boolean = false
        private set

    private var speechMs: Long = 0L
    private var continuousSilenceMs: Long = 0L

    fun onFrame(frame: ShortArray): Decision {
        elapsedMs += frameMs
        val rms = computeRms(frame)

        if (rms >= speechThresholdRms) {
            speechMs += frameMs
            continuousSilenceMs = 0L
            if (speechMs >= minSpeechMs) {
                speechDetected = true
            }
        } else {
            speechMs = 0L
            if (speechDetected) {
                continuousSilenceMs += frameMs
            }
        }

        if (elapsedMs >= maxDurationMs) {
            return if (speechDetected) Decision.DONE else Decision.NO_SPEECH_TIMEOUT
        }
        if (speechDetected) {
            if (continuousSilenceMs >= silenceToStopMs) {
                return Decision.DONE
            }
        } else if (elapsedMs >= noSpeechTimeoutMs) {
            return Decision.NO_SPEECH_TIMEOUT
        }
        return Decision.CONTINUE
    }

    companion object {
        fun computeRms(frame: ShortArray): Double {
            if (frame.isEmpty()) return 0.0
            var sumSq = 0.0
            for (sample in frame) {
                val d = sample.toDouble()
                sumSq += d * d
            }
            return sqrt(sumSq / frame.size)
        }
    }
}
