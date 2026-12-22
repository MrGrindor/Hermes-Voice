package com.hermesvoice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PcmFrameAssemblerTest {

    @Test
    fun reassembles700SampleShortReadsInto1600SampleFramesAndFlushesRemainder() {
        val assembler = PcmFrameAssembler(frameSize = 1600)

        val read1 = ShortArray(700) { i -> (i + 1).toShort() }
        val read2 = ShortArray(700) { i -> (701 + i).toShort() }
        val read3 = ShortArray(700) { i -> (1401 + i).toShort() }

        assertEquals(0, assembler.append(read1).size)
        assertEquals(700, assembler.pendingSamples)

        assertEquals(0, assembler.append(read2).size)
        assertEquals(1400, assembler.pendingSamples)

        val frames = assembler.append(read3)
        assertEquals(1, frames.size)
        assertEquals(1600, frames[0].size)
        val expectedFrame = ShortArray(1600) { i -> (i + 1).toShort() }
        assertArrayEquals(expectedFrame, frames[0])
        assertEquals(500, assembler.pendingSamples)

        val remainder = assembler.flush()
        assertEquals(500, remainder?.size)
        val expectedRemainder = ShortArray(500) { i -> (1601 + i).toShort() }
        assertArrayEquals(expectedRemainder, remainder)
        assertEquals(0, assembler.pendingSamples)
        assertNull(assembler.flush())
    }

    @Test
    fun supportsPartialReadCountAndMultipleFramesPerAppend() {
        val assembler = PcmFrameAssembler(frameSize = 4)
        val readBuf = ShortArray(10) { i -> (i * 10).toShort() }

        // Only first 9 samples are valid (like AudioRecord returning count < buf.size)
        val frames = assembler.append(readBuf, count = 9)
        assertEquals(2, frames.size)
        assertArrayEquals(shortArrayOf(0, 10, 20, 30), frames[0])
        assertArrayEquals(shortArrayOf(40, 50, 60, 70), frames[1])

        val remainder = assembler.flush()
        assertArrayEquals(shortArrayOf(80), remainder)
        assertNull(assembler.flush())
    }

    @Test
    fun exactFrameReadsLeaveNoRemainder() {
        val assembler = PcmFrameAssembler(frameSize = 1600)
        val chunk = ShortArray(1600) { 42 }

        val frames = assembler.append(chunk)
        assertEquals(1, frames.size)
        assertArrayEquals(chunk, frames[0])
        assertNull(assembler.flush())
    }
}
