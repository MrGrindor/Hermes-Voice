package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class SpeakableTextTest {

    @Test
    fun plainTextPassesThroughUnchanged() {
        val filter = SpeakableText()
        assertEquals("Hello world.", filter.feed("Hello world."))
        assertEquals("", filter.finish())
    }

    @Test
    fun multiplePlainChunksPassThroughInOrder() {
        val filter = SpeakableText()
        val out = StringBuilder()
        for (chunk in listOf("Setting ", "a timer ", "for five ", "minutes.")) {
            out.append(filter.feed(chunk))
        }
        out.append(filter.finish())
        assertEquals("Setting a timer for five minutes.", out.toString())
    }

    @Test
    fun deviceBlockSuppressedAtEverySingleSplitPoint() {
        val prefix = "Setting a timer.\n"
        val block = "```hermes-device\n{\"actions\":[]}\n```"
        val suffix = "\nAnything else?"
        val full = prefix + block + suffix

        for (split in 0..full.length) {
            val filter = SpeakableText()
            val out = StringBuilder()
            out.append(filter.feed(full.substring(0, split)))
            out.append(filter.feed(full.substring(split)))
            out.append(filter.finish())
            assertEquals("Failed at split=$split", prefix + suffix, out.toString())
            assertFalse("Leaked fence at split=$split", out.contains("`"))
        }
    }

    @Test
    fun deviceBlockSuppressedWhenFedOneCharAtATime() {
        val prefix = "Done.\n"
        val full = "${prefix}```hermes-device\n{\"actions\":[]}\n```\nAfter."
        val filter = SpeakableText()
        val out = StringBuilder()
        for (ch in full) {
            out.append(filter.feed(ch.toString()))
        }
        out.append(filter.finish())
        assertEquals("$prefix\nAfter.", out.toString())
    }

    @Test
    fun deviceBlockSplitAcrossThreeChunksAtAllBoundaries() {
        val prefix = "Ok "
        val block = "```hermes-device\n{\"actions\":[]}\n```"
        val full = "$prefix$block\ntrailing"
        // Exercise every 2-cut split across the opening fence region.
        val fenceEnd = prefix.length + "```hermes-device".length + 2
        for (i in 0..fenceEnd) {
            for (j in i..fenceEnd) {
                val filter = SpeakableText()
                val out = StringBuilder()
                out.append(filter.feed(full.substring(0, i)))
                out.append(filter.feed(full.substring(i, j)))
                out.append(filter.feed(full.substring(j)))
                out.append(filter.finish())
                assertEquals("Failed at ($i,$j)", "$prefix\ntrailing", out.toString())
            }
        }
    }

    private fun speak(vararg chunks: String): String {
        val filter = SpeakableText()
        return chunks.joinToString("") { filter.feed(it) } + filter.finish()
    }

    /** Feeds [text] whole, one character at a time and split at every point; all must agree. */
    private fun assertSpoken(expected: String, text: String) {
        assertEquals(expected, speak(text))
        assertEquals(expected, speak(*text.map { it.toString() }.toTypedArray()))
        for (i in 0..text.length) assertEquals("split=$i", expected, speak(text.take(i), text.drop(i)))
    }

    @Test
    fun textAroundAnInlineDeviceBlockIsSpoken() {
        assertSpoken("Sure.  Anything else?", "Sure. ```hermes-device {\"actions\":[]}``` Anything else?")
    }

    @Test
    fun fenceCaseAndSpacingVariantsAreSuppressed() {
        assertSpoken("A  B", "A ``` HERMES-DEVICE\n{\"actions\":[]}\n``` B")
        assertSpoken("A  B", "A ```\thermes-Device{\"actions\":[]}``` B")
        assertSpoken("A  B", "A ````hermes-device\n```\n```` B")
    }

    @Test
    fun ordinaryCodeBlocksAreSuppressedButInlineCodeIsNot() {
        assertSpoken(
            "Run `ls -la` or ``double`` and  done.",
            "Run `ls -la` or ``double`` and ```kotlin\nval x = `1`\n``` done.",
        )
    }

    @Test
    fun outerFenceWithAQuotedDeviceBlockIsFullySuppressed() {
        val block = "```hermes-device\n{\"actions\":[]}\n```"
        assertSpoken("See:\n\nThat is it.", "See:\n```\n$block\n```\nThat is it.")
        assertSpoken("See:\n\nThat is it.", "See:\n````markdown\n$block\n````\nThat is it.")
    }

    @Test
    fun unterminatedBlocksStaySuppressed() {
        assertSpoken("Hi ", "Hi ```hermes-device\n{\"actions\":[]}")
        assertSpoken("Hi ", "Hi ````hermes-device\n{\"actions\":[]}\n```")
        assertSpoken("A ", "A ```her` ```hermes-device\n{\"actions\":[]}\n```")
    }

    @Test
    fun onlyBackticksThatAreNoFenceAreFlushedByFinish() {
        for (partial in listOf("`", "``", "```", "```h", "```hermes-devic", "``` hermes-device")) {
            val filter = SpeakableText()
            assertEquals("Hello ", filter.feed("Hello $partial"))
            assertEquals("For '$partial'", if (partial.length < 3) partial else "", filter.finish())
            assertEquals("", filter.finish())
        }
    }

    @Test
    fun emptyDeltasAreIgnored() {
        val filter = SpeakableText()
        assertEquals("", filter.feed(""))
        assertEquals("Hi", filter.feed("Hi"))
        assertEquals("", filter.feed(""))
        assertEquals("", filter.finish())
    }
}
