package com.hermesvoice

/** Drops the non-speech around an utterance, so less audio is uploaded and transcribed. */
internal object PcmTrim {
    /** Frames from the onset of speech until [VoiceEndpointer] reports it (its `minSpeechMs`). */
    const val DETECTION_FRAMES = 3

    /**
     * The part of [frames] from [preRollFrames] before speech began until [postRollFrames] after it
     * ended. [thresholdRms] is the level at the end of the recording, which continuous speech or
     * rising noise lifts, so quiet words may be below it:
     * - the start is taken from [speechDetectedIndex] (see [VoiceEndpointer.speechDetectedAtIndex]),
     *   and only without one from the first frame that reaches the threshold;
     * - the end is only trimmed when the utterance [endedOnSilence].
     */
    fun trimFrames(
        frames: List<ShortArray>,
        thresholdRms: Double,
        speechDetectedIndex: Int?,
        endedOnSilence: Boolean,
        preRollFrames: Int = 5,
        postRollFrames: Int = 3,
    ): List<ShortArray> {
        if (frames.isEmpty()) return emptyList()
        val isLoud = { frame: ShortArray -> VoiceEndpointer.computeRms(frame) >= thresholdRms }

        val wantedStart = if (speechDetectedIndex != null) {
            speechDetectedIndex - (DETECTION_FRAMES + preRollFrames)
        } else {
            frames.indexOfFirst(isLoud) - preRollFrames // negative, so 0, when there is none
        }
        val start = wantedStart.coerceIn(0, frames.lastIndex)

        val lastLoud = if (endedOnSilence) frames.indexOfLast(isLoud) else -1
        val end = if (lastLoud >= 0) minOf(lastLoud + postRollFrames, frames.lastIndex) else frames.lastIndex

        return frames.subList(start, maxOf(start, end) + 1)
    }

    fun flatten(frames: List<ShortArray>): ShortArray {
        val out = ShortArray(frames.sumOf { it.size })
        var offset = 0
        for (frame in frames) {
            frame.copyInto(out, offset)
            offset += frame.size
        }
        return out
    }
}
