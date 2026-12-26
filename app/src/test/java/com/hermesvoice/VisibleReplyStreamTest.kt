package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisibleReplyStreamTest {
    private val timer = """{"type":"set_timer","seconds":300}"""

    private fun stream(vararg chunks: String): VisibleReplyStream {
        val s = VisibleReplyStream()
        for (chunk in chunks) s.append(chunk)
        return s
    }

    @Test
    fun plainTextAcrossChunks() {
        assertEquals("Hello, world!", stream("Hello", ", ", "world", "!").visible())
        assertEquals("Hello, world!", stream("Hello, world!").visible())
        assertEquals("", stream("").visible())
    }

    @Test
    fun splitCrLfIsNormalisedLikeWholeText() {
        assertEquals("a\nb", stream("a\r", "\nb").visible())
        assertEquals("a\nb", stream("a\r\nb").visible())
        assertEquals("a\nb", stream("a", "\r\n", "b").visible())
    }

    @Test
    fun loneCrIsANewline() {
        assertEquals("a\nb", stream("a\rb").visible())
        assertEquals("a\n\nb", stream("a\r\rb").visible())
    }

    @Test
    fun deviceBlockStaysHiddenAcrossChunkBoundaries() {
        val full = "Setting it.\n```hermes-device\n$timer\n```\nDone?"
        for (len in 0..full.length) {
            assertEquals("len=$len", DeviceActionParser.visibleReply(full.take(len)), stream(full.take(len)).visible())
        }
        val charByChar = VisibleReplyStream()
        for (c in full) charByChar.append(c.toString())
        assertEquals("Setting it.\nDone?", charByChar.visible())
    }

    @Test
    fun inlineSpacedAndCaseDeviceBlocksAreHidden() {
        for (block in listOf(
            "```hermes-device $timer ```",
            "```  HERMES-DEVICE\n$timer\n```",
            "```Hermes-Device\n$timer\n```  ",
        )) {
            val full = "Before $block after"
            val visible = stream(full).visible()
            assertEquals(DeviceActionParser.visibleReply(full), visible)
            assertFalse("block hidden: $visible", visible.contains("set_timer"))
            assertTrue(visible, visible.startsWith("Before") && visible.endsWith("after"))
        }
    }

    @Test
    fun quotedDeviceBlockInsideACodeBlockStaysVisible() {
        for (quoted in listOf(
            "````\n```hermes-device\n$timer\n```\n````",
            "```\n```hermes-device\n$timer\n```\n```",
        )) {
            val full = "Quote:\n$quoted\nEnd."
            assertEquals(full, stream(full).visible())
            assertEquals(DeviceActionParser.visibleReply(full), stream(full).visible())
        }
    }

    @Test
    fun nestedAndUnclosedFences() {
        val unclosedDevice = "Answer.\n```hermes-device\n$timer"
        assertEquals("Answer.", stream(unclosedDevice).visible())
        assertEquals(DeviceActionParser.visibleReply(unclosedDevice), stream(unclosedDevice).visible())
        val unclosedCode = "```kotlin\nval x = 1"
        assertEquals(unclosedCode, stream(unclosedCode).visible())
        val twoBlocks = "A\n```hermes-device\n$timer\n```\nB\n```hermes-device\n$timer\n```\nC"
        assertEquals("A\nB\nC", stream(twoBlocks).visible())
    }

    @Test
    fun openingFenceSplitAcrossChunksStaysHiddenWhileStreaming() {
        for (partial in listOf("`", "``", "```", "```h", "```herm", "```hermes-device", "```hermes-device\n")) {
            assertEquals("Ok.", stream("Ok.\n", partial).visible())
        }
    }

    @Test
    fun parityWithVisibleReplyFedOneCharAtATime() {
        val inputs = listOf(
            "plain text, no blocks at all",
            "Answer.\n```hermes-device\n$timer\n```\nMore?",
            "Setting it. ```hermes-device\n$timer\n``` Anything else?",
            "```kotlin\nval x = 1\n```\nDone.",
            "Quote:\n````\n```hermes-device\n$timer\n```\n````\nEnd.",
            "Quote:\n```\n```hermes-device\n$timer\n```\n```\nEnd.",
            "unclosed ```hermes-device\n$timer",
            "unclosed code ```kotlin\nval x",
            "inline ```hermes-device $timer ``` after",
            "spaced ``` HERMES-Device\n$timer\n``` tail",
            "multi\n\n\n\nnewlines   and  spaces",
            "  leading and trailing   \n\n",
            "a\r\nb\rc\r\n",
            "backticks `` not a fence and `x` inline",
            "two blocks ```hermes-device\n$timer\n``` mid ```hermes-device\n$timer\n``` end",
            "text ```hermes-device unterminated to the end",
            "```hermes-device\n$timer\n```\n```hermes-device\n$timer\n```",
            "line one\n\n```hermes-device\n$timer\n```\n\nline two",
            "trailing spaces   ",
            "\n\n\n",
            "a\n```hermes-device\n$timer\n```",
        )
        for (input in inputs) {
            val s = VisibleReplyStream()
            val accumulated = StringBuilder()
            for (c in input) {
                s.append(c.toString())
                accumulated.append(c)
                assertEquals(
                    "input=${input.replace("\n", "\\n")} after ${accumulated.length} chars",
                    DeviceActionParser.visibleReply(accumulated.toString()),
                    s.visible(),
                )
            }
            // Also as a few larger chunks.
            val chunked = VisibleReplyStream()
            var i = 0
            while (i < input.length) {
                val step = 1 + (i * 7 + 3) % 5
                chunked.append(input.substring(i, minOf(input.length, i + step)))
                i += step
                assertEquals(
                    "chunked input=${input.replace("\n", "\\n")} at $i",
                    DeviceActionParser.visibleReply(input.take(i)),
                    chunked.visible(),
                )
            }
        }
    }
}
