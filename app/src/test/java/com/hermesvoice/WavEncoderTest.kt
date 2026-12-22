package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavEncoderTest {

    @Test
    fun headerFieldsAndDataLengthForDefaultSampleRate() {
        val samples = shortArrayOf(0, 1000, -1000, 0x1234, Short.MAX_VALUE, Short.MIN_VALUE)
        val wav = WavEncoder.encode(samples)

        val expectedDataSize = samples.size * 2
        assertEquals(44 + expectedDataSize, wav.size)

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals(36 + expectedDataSize, buf.getInt(4))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals(16, buf.getInt(16))
        assertEquals(1.toShort(), buf.getShort(20)) // PCM
        assertEquals(1.toShort(), buf.getShort(22)) // Mono
        assertEquals(16000, buf.getInt(24)) // Sample rate
        assertEquals(32000, buf.getInt(28)) // Byte rate = 16000 * 1 * 2
        assertEquals(2.toShort(), buf.getShort(32)) // Block align = 1 * 2
        assertEquals(16.toShort(), buf.getShort(34)) // Bits per sample
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        assertEquals(expectedDataSize, buf.getInt(40))

        for (i in samples.indices) {
            assertEquals(samples[i], buf.getShort(44 + i * 2))
        }
    }

    @Test
    fun emptyPcmProducesValid44ByteHeader() {
        val wav = WavEncoder.encode(ShortArray(0))
        assertEquals(44, wav.size)
        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36, buf.getInt(4))
        assertEquals(0, buf.getInt(40))
    }

    @Test
    fun customSampleRateUpdatesByteRate() {
        val wav = WavEncoder.encode(shortArrayOf(1, 2, 3, 4), sampleRate = 8000)
        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(8000, buf.getInt(24))
        assertEquals(16000, buf.getInt(28))
        assertEquals(8, buf.getInt(40))
    }
}
