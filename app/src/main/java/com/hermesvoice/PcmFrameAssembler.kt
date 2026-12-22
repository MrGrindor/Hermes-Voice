package com.hermesvoice

/**
 * Accumulates variable-length PCM reads into exact fixed-size frames so
 * frame-based VAD timing does not drift when AudioRecord returns short reads.
 */
class PcmFrameAssembler(
    val frameSize: Int = 1600,
) {
    init {
        require(frameSize > 0) { "frameSize must be positive" }
    }

    private val buffer = ShortArray(frameSize)
    private var bufferedCount = 0

    val pendingSamples: Int
        get() = bufferedCount

    fun append(samples: ShortArray, count: Int = samples.size): List<ShortArray> {
        require(count in 0..samples.size) { "count $count out of bounds for size ${samples.size}" }
        if (count == 0) return emptyList()

        val frames = ArrayList<ShortArray>()
        var srcOffset = 0
        var remaining = count

        while (remaining > 0) {
            val needed = frameSize - bufferedCount
            val toCopy = minOf(needed, remaining)
            samples.copyInto(
                destination = buffer,
                destinationOffset = bufferedCount,
                startIndex = srcOffset,
                endIndex = srcOffset + toCopy,
            )
            bufferedCount += toCopy
            srcOffset += toCopy
            remaining -= toCopy

            if (bufferedCount == frameSize) {
                frames.add(buffer.copyOf())
                bufferedCount = 0
            }
        }
        return frames
    }

    fun flush(): ShortArray? {
        if (bufferedCount == 0) return null
        val remainder = buffer.copyOf(bufferedCount)
        bufferedCount = 0
        return remainder
    }
}
