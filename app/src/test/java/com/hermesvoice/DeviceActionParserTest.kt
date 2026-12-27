package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceActionParserTest {

    @Test
    fun singleBlockWithActionsObject() {
        val raw = """
            Setting a 5 minute pasta timer.
            ```hermes-device
            {"actions":[{"type":"set_timer","seconds":300,"label":"Pasta"}]}
            ```
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Setting a 5 minute pasta timer.", parsed.text)
        assertEquals(1, parsed.actions.size)
        assertEquals("set_timer", parsed.actions[0].type)
        assertEquals(300, parsed.actions[0].intArg("seconds"))
        assertEquals("Pasta", parsed.actions[0].stringArg("label"))
    }

    @Test
    fun singleActionObjectWithoutWrapper() {
        val raw = """
            Turning the flashlight on.
            ```hermes-device
            {"type":"flashlight","on":true}
            ```
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Turning the flashlight on.", parsed.text)
        assertEquals(1, parsed.actions.size)
        assertEquals("flashlight", parsed.actions[0].type)
        assertEquals(true, parsed.actions[0].booleanArg("on"))
    }

    @Test
    fun multipleActionsInOneBlockAndAcrossBlocks() {
        val raw = """
            Got it.

            ```hermes-device
            {"actions":[{"type":"set_timer","seconds":"60","label":"Tea"},{"type":"flashlight","on":false}]}
            ```

            Also clearing reminders.

            ```hermes-device
            {"type":"cancel_reminders"}
            ```
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Got it.\n\nAlso clearing reminders.", parsed.text)
        assertEquals(3, parsed.actions.size)
        assertEquals("set_timer", parsed.actions[0].type)
        assertEquals(60, parsed.actions[0].intArg("seconds"))
        assertEquals("flashlight", parsed.actions[1].type)
        assertEquals(false, parsed.actions[1].booleanArg("on"))
        assertEquals("cancel_reminders", parsed.actions[2].type)
    }

    @Test
    fun bareArrayBlock() {
        val raw = """
            Opening Spotify and searching.
            ```hermes-device
            [{"type":"open_app","name":"Spotify"},{"type":"web_search","query":"weather"}]
            ```
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Opening Spotify and searching.", parsed.text)
        assertEquals(2, parsed.actions.size)
        assertEquals("open_app", parsed.actions[0].type)
        assertEquals("Spotify", parsed.actions[0].stringArg("name"))
        assertEquals("web_search", parsed.actions[1].type)
        assertEquals("weather", parsed.actions[1].stringArg("query"))
    }

    @Test
    fun mediaActionsRoundTrip() {
        val raw = """
            Pausing, then playing a playlist.
            ```hermes-device
            {"actions":[{"type":"media_control","action":"pause"},{"type":"play_playlist","name":"Example Playlist - Spotify"}]}
            ```
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Pausing, then playing a playlist.", parsed.text)
        assertEquals(2, parsed.actions.size)
        assertEquals("media_control", parsed.actions[0].type)
        assertEquals("pause", parsed.actions[0].stringArg("action"))
        assertEquals("play_playlist", parsed.actions[1].type)
        assertEquals("Example Playlist - Spotify", parsed.actions[1].stringArg("name"))
        assertFalse(parsed.unreadableDeviceBlock)
    }

    @Test
    fun noBlockLeavesTextUnchanged() {
        val raw = "The capital of France is Paris."
        val parsed = DeviceActionParser.parse(raw)
        assertEquals(raw, parsed.text)
        assertTrue(parsed.actions.isEmpty())
    }

    @Test
    fun malformedJsonBlockIsIgnoredAndStripped() {
        val raw = """
            Here is your answer.
            ```hermes-device
            {"actions": [not valid json}
            ```
            Anything else?
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Here is your answer.\nAnything else?", parsed.text)
        assertTrue(parsed.actions.isEmpty())
    }

    @Test
    fun missingOrEmptyTypeIsIgnored() {
        val raw = """
            Done checking.
            ```hermes-device
            {"actions":[{"seconds":10},{"type":"   "},{"type":"set_alarm","hour":7,"minute":30}]}
            ```
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Done checking.", parsed.text)
        assertEquals(1, parsed.actions.size)
        assertEquals("set_alarm", parsed.actions[0].type)
        assertEquals(7, parsed.actions[0].intArg("hour"))
        assertEquals(30, parsed.actions[0].intArg("minute"))
    }

    @Test
    fun crlfAndTrailingWhitespaceHandled() {
        val raw = "Timer started.\r\n```hermes-device   \r\n{\"actions\":[{\"type\":\"set_timer\",\"seconds\":120}]}\r\n```  \r\n"
        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Timer started.", parsed.text)
        assertEquals(1, parsed.actions.size)
        assertEquals("set_timer", parsed.actions[0].type)
        assertEquals(120, parsed.actions[0].intArg("seconds"))
    }

    @Test
    fun unclosedFenceParsesRestAsBody() {
        val raw = "Calling Mom.\n```hermes-device\n{\"actions\":[{\"type\":\"call\",\"target\":\"Mom\"}]}"
        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Calling Mom.", parsed.text)
        assertEquals(1, parsed.actions.size)
        assertEquals("call", parsed.actions[0].type)
        assertEquals("Mom", parsed.actions[0].stringArg("target"))
    }

    @Test
    fun cleanTextFallbackWhenOnlyActionBlockPresent() {
        val raw = """
            ```hermes-device
            {"actions":[{"type":"flashlight","on":true}]}
            ```
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Done.", parsed.text)
        assertEquals(1, parsed.actions.size)
        assertEquals("flashlight", parsed.actions[0].type)
    }

    @Test
    fun collapsesTripleNewlinesToDouble() {
        val raw = "Line one.\n\n\n\nLine two."
        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Line one.\n\nLine two.", parsed.text)
    }

    @Test
    fun capsActionsAtFiveInOrder() {
        val raw = """
            Running actions.
            ```hermes-device
            {"actions":[
                {"type":"set_timer","seconds":10,"label":"A"},
                {"type":"set_timer","seconds":20,"label":"B"},
                {"type":"set_timer","seconds":30,"label":"C"},
                {"type":"set_timer","seconds":40,"label":"D"},
                {"type":"set_timer","seconds":50,"label":"E"},
                {"type":"set_timer","seconds":60,"label":"F"},
                {"type":"set_timer","seconds":70,"label":"G"}
            ]}
            ```
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Running actions.", parsed.text)
        assertEquals(5, parsed.actions.size)
        assertEquals(listOf("A", "B", "C", "D", "E"), parsed.actions.map { it.stringArg("label") })
    }

    @Test
    fun deduplicatesExactActionsPreservingFirstOccurrence() {
        val raw = """
            Doing tasks.
            ```hermes-device
            {"actions":[
                {"type":"set_timer","seconds":60,"label":"Tea"},
                {"type":"flashlight","on":true},
                {"label":"Tea","seconds":60,"type":"set_timer"},
                {"type":"set_timer","seconds":120,"label":"Tea"},
                {"type":"flashlight","on":true},
                {"type":"open_app","name":"Clock"},
                {"type":"web_search","query":"news"},
                {"type":"cancel_reminders"},
                {"type":"open_app","name":"Maps"}
            ]}
            ```
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals(5, parsed.actions.size)
        assertEquals("set_timer", parsed.actions[0].type)
        assertEquals(60, parsed.actions[0].intArg("seconds"))
        assertEquals("flashlight", parsed.actions[1].type)
        assertEquals("set_timer", parsed.actions[2].type)
        assertEquals(120, parsed.actions[2].intArg("seconds"))
        assertEquals("open_app", parsed.actions[3].type)
        assertEquals("Clock", parsed.actions[3].stringArg("name"))
        assertEquals("web_search", parsed.actions[4].type)
    }

    @Test
    fun deeplyNestedJsonBlockIsIgnoredWithoutCrashing() {
        val deepArray = "[".repeat(2000) + "]".repeat(2000)
        val deepObject = "{\"a\":".repeat(100) + "1" + "}".repeat(100)
        val raw = """
            Safe reply text.
            ```hermes-device
            $deepArray
            ```
            ```hermes-device
            $deepObject
            ```
        """.trimIndent()

        val parsed = DeviceActionParser.parse(raw)
        assertEquals("Safe reply text.", parsed.text)
        assertTrue(parsed.actions.isEmpty())
    }

    @Test
    fun nonFiniteNumbersAreNotIntegers() {
        for (value in listOf("NaN", "Infinity", "-Infinity", Double.NaN, Double.POSITIVE_INFINITY)) {
            assertEquals("$value", null, DeviceAction("set_alarm", mapOf("hour" to value)).intArg("hour"))
        }
        assertEquals(7, DeviceAction("set_alarm", mapOf("hour" to "7")).intArg("hour"))
    }

    private val timer = """{"actions":[{"type":"set_timer","seconds":600}]}"""

    @Test
    fun blockOnTheSameLineAsTextRuns() {
        val parsed = DeviceActionParser.parse("Done. ```hermes-device $timer```")
        assertEquals("Done.", parsed.text)
        assertEquals(listOf("set_timer"), parsed.actions.map { it.type })
        assertEquals(600, parsed.actions[0].intArg("seconds"))
        assertFalse(parsed.unreadableDeviceBlock)

        val between = DeviceActionParser.parse("Before ```hermes-device\n$timer\n``` after.")
        assertEquals("Before after.", between.text)
        assertEquals(1, between.actions.size)
    }

    @Test
    fun fenceCaseAndSpacingVariantsAreAccepted() {
        for (fence in listOf("``` HERMES-DEVICE", "``` hermes-device", "```Hermes-Device  ", "````hermes-device")) {
            val ticks = fence.takeWhile { it == '`' }
            val parsed = DeviceActionParser.parse("Ok.\n$fence\n$timer\n$ticks\nBye.")
            assertEquals(fence, "Ok.\nBye.", parsed.text)
            assertEquals(fence, 1, parsed.actions.size)
        }
    }

    @Test
    fun otherInfoStringsAreOrdinaryCode() {
        for (info in listOf("hermes-devices", "hermes-device-2", "json", "")) {
            val raw = "Look:\n```$info\n$timer\n```"
            val parsed = DeviceActionParser.parse(raw)
            assertEquals(raw, parsed.text)
            assertTrue(parsed.actions.isEmpty())
            assertFalse(parsed.unreadableDeviceBlock)
        }
    }

    @Test
    fun unterminatedTruncatedBlockIsUnreadableAndRemoved() {
        for (tail in listOf("", "\n", "\n{\"actions\":[{\"type\":\"set_ti")) {
            val parsed = DeviceActionParser.parse("Setting it.\n```hermes-device$tail")
            assertEquals("Setting it.", parsed.text)
            assertTrue(parsed.actions.isEmpty())
            assertTrue(tail, parsed.unreadableDeviceBlock)
        }
    }

    @Test
    fun blocksQuotedInsideAnOuterFenceDoNotRun() {
        val block = "```hermes-device\n$timer\n```"
        for (outer in listOf("```", "````")) {
            for (info in listOf("", "markdown")) {
                val raw = "The page says:\n$outer$info\n$block\n$outer\nThat is all."
                val parsed = DeviceActionParser.parse(raw)
                assertEquals(raw, parsed.text)
                assertTrue(raw, parsed.actions.isEmpty())
                assertFalse(parsed.unreadableDeviceBlock)
            }
        }
    }

    @Test
    fun aRealBlockAfterAQuotedOneStillRuns() {
        val quoted = "```\n```hermes-device\n{\"type\":\"flashlight\",\"on\":true}\n```\n```"
        val parsed = DeviceActionParser.parse("$quoted\n```hermes-device\n$timer\n```")
        assertEquals(quoted, parsed.text)
        assertEquals(listOf("set_timer"), parsed.actions.map { it.type })
    }

    @Test
    fun blocksWithoutAnyActionAreUnreadable() {
        for (body in listOf("{\"actions\": [not valid}", "", "{\"actions\":[]}", "{\"seconds\":5}", "\"text\"")) {
            val parsed = DeviceActionParser.parse("Answer.\n```hermes-device\n$body\n```\nMore?")
            assertEquals("Answer.\nMore?", parsed.text)
            assertTrue(parsed.actions.isEmpty())
            assertTrue(body, parsed.unreadableDeviceBlock)
        }
        // A repeated action is not run twice, but it was readable.
        val block = "```hermes-device\n$timer\n```"
        assertFalse(DeviceActionParser.parse("$block\n$block").unreadableDeviceBlock)
        assertFalse(DeviceActionParser.parse("No block.").unreadableDeviceBlock)
    }

    @Test
    fun visibleReplyHidesDeviceBlocksWhileTheyStream() {
        val full = "Setting it. ```hermes-device\n$timer\n``` Anything else?"
        val blockStart = full.indexOf('`')
        val blockEnd = full.lastIndexOf('`') + 1
        for (length in 0..full.length) {
            val expected = when {
                length <= blockStart -> full.take(length).trim()
                length <= blockEnd -> "Setting it."
                else -> ("Setting it. " + full.substring(blockEnd, length).trim()).trim()
            }
            assertEquals("length=$length", expected, DeviceActionParser.visibleReply(full.take(length)))
        }
        for (partial in listOf("`", "``", "```", "```herm", "``` HERMES-dev", "```hermes-device")) {
            assertEquals(partial, "Ok.", DeviceActionParser.visibleReply("Ok.\n$partial"))
        }
    }

    @Test
    fun visibleReplyKeepsMarkdownAndQuotedBlocks() {
        for (text in listOf(
            "Run `ls` now",
            "```kotlin\nval x = 1",
            "```kotlin\nval x = 1\n```\nDone.",
            "Quote:\n````\n```hermes-device\n$timer\n```\n````\nEnd.",
            "Quote:\n```\n```hermes-device\n$timer\n```\n```\nEnd.",
        )) {
            assertEquals(text, DeviceActionParser.visibleReply(text))
        }
    }
}
