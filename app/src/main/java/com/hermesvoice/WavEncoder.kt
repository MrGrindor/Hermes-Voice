package com.hermesvoice

import java.nio.ByteBuffer
import java.nio.ByteOrder

object WavEncoder {
    private const val HEADER_SIZE = 44
    private const val NUM_CHANNELS: Short = 1
    private const val BITS_PER_SAMPLE: Short = 16
    private const val PCM_FORMAT: Short = 1

    fun encode(pcm: ShortArray, sampleRate: Int = 16000): ByteArray {
        val dataSize = pcm.size * 2
        val byteRate = sampleRate * NUM_CHANNELS * (BITS_PER_SAMPLE / 8)
        val blockAlign = (NUM_CHANNELS * (BITS_PER_SAMPLE / 8)).toShort()

        val buffer = ByteBuffer.allocate(HEADER_SIZE + dataSize).order(ByteOrder.LITTLE_ENDIAN)

        // RIFF header
        buffer.put('R'.code.toByte())
        buffer.put('I'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.put('F'.code.toByte())
        buffer.putInt(36 + dataSize)
        buffer.put('W'.code.toByte())
        buffer.put('A'.code.toByte())
        buffer.put('V'.code.toByte())
        buffer.put('E'.code.toByte())

        // fmt subchunk
        buffer.put('f'.code.toByte())
        buffer.put('m'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put(' '.code.toByte())
        buffer.putInt(16)
        buffer.putShort(PCM_FORMAT)
        buffer.putShort(NUM_CHANNELS)
        buffer.putInt(sampleRate)
        buffer.putInt(byteRate)
        buffer.putShort(blockAlign)
        buffer.putShort(BITS_PER_SAMPLE)

        // data subchunk
        buffer.put('d'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.put('t'.code.toByte())
        buffer.put('a'.code.toByte())
        buffer.putInt(dataSize)

        for (sample in pcm) {
            buffer.putShort(sample)
        }
        return buffer.array()
    }
}
