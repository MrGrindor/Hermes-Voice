package com.hermesvoice

import kotlin.math.sqrt

/**
 * Decides from frame levels when an utterance has ended. By default speech is anything at or above
 * [speechThresholdRms]; with [adaptiveLevel] (car and phone microphones) that level follows the
 * noise floor. With [speechAlreadyDetected] the first frame is already part of an utterance (barge-in),
 * so only its end is looked for.
 */
class VoiceEndpointer(
    val frameMs: Long = 100L,
    val speechThresholdRms: Double = 800.0,
    val silenceToStopMs: Long = 1200L,
    val minSpeechMs: Long = 300L,
    val noSpeechTimeoutMs: Long = 6000L,
    val maxDurationMs: Long = 15000L,
    private val adaptiveLevel: AdaptiveSpeechLevel? = null,
    speechAlreadyDetected: Boolean = false,
) {
    enum class Decision {
        CONTINUE,
        DONE,
        NO_SPEECH_TIMEOUT,
    }

    var elapsedMs: Long = 0L
        private set

    var speechDetected: Boolean = speechAlreadyDetected
        private set

    /** 0-based index of the frame that first set [speechDetected]; speech itself began a little earlier. */
    var speechDetectedAtIndex: Int? = null
        private set

    /** Whether [Decision.DONE] came from [maxDurationMs], so the speaker may not have finished. */
    var endedAtMaxDuration: Boolean = false
        private set

    private var frameIndex: Int = -1
    private var speechMs: Long = 0L
    private var continuousSilenceMs: Long = 0L

    fun onFrame(frame: ShortArray): Decision {
        elapsedMs += frameMs
        frameIndex++
        val rms = computeRms(frame)

        adaptiveLevel?.observe(rms)
        val threshold = when {
            adaptiveLevel == null -> speechThresholdRms
            speechDetected -> adaptiveLevel.releaseThresholdRms
            else -> adaptiveLevel.thresholdRms
        }

        if (rms >= threshold) {
            speechMs += frameMs
            continuousSilenceMs = 0L
            if (speechMs >= minSpeechMs && isSpeechRun()) {
                markSpeechDetected()
            }
        } else {
            if (!speechDetected && wasShortUtterance()) {
                markSpeechDetected()
            }
            speechMs = 0L
            if (speechDetected) {
                continuousSilenceMs += frameMs
            }
        }

        if (elapsedMs >= maxDurationMs) {
            endedAtMaxDuration = speechDetected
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

    private fun markSpeechDetected() {
        speechDetected = true
        if (speechDetectedAtIndex == null) speechDetectedAtIndex = frameIndex
    }

    private fun isSpeechRun(): Boolean = adaptiveLevel == null ||
        adaptiveLevel.isSpeechRun((speechMs / frameMs).toInt(), (minSpeechMs / frameMs).toInt())

    private fun wasShortUtterance(): Boolean = adaptiveLevel != null &&
        adaptiveLevel.isShortUtterance((speechMs / frameMs).toInt(), (minSpeechMs / frameMs).toInt())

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
