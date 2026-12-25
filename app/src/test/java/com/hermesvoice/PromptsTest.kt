package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptsTest {

    /** The exact prompt a turn sent before screen context existed — `build(text)` must not change. */
    private val legacyPrompt = """
        [Hermes Voice phone context: the user is speaking through their Android phone app; your reply will be read aloud, so keep it short (1-2 sentences, plain text, no markdown lists).
        If the user asks for a phone action, ALSO include one fenced block exactly like:
        ```hermes-device
        {"actions":[{"type":"set_timer","seconds":300,"label":"Pasta"}]}
        ```
        Available actions: set_timer{seconds,label}, set_alarm{hour,minute,label}, set_reminder{text,in_seconds|in_minutes|when_iso}, open_app{name}, web_search{query}, call{target}, flashlight{on}, cancel_reminders. Omit the block when no phone action is needed.
        The hermes-device block is read by the app and never spoken aloud: whenever a phone action is requested you must include it, even if you are told not to use code blocks or markdown. Keep the rest of the reply short and plain. If the user asks which song has certain lyrics (they quote, sing or mishear lines), call the identify_song tool with the words they said and answer with the title and artist it returns; if it finds nothing or the tool is unavailable, say you couldn't identify it and never guess.]

        User said: "Set a 5 minute pasta timer"
    """.trimIndent()

    @Test
    fun promptIncludesQuotedUserTextDeviceFenceAndAllActions() {
        val userUtterance = "Set a 5 minute pasta timer"
        val prompt = Prompts.build(userUtterance)

        assertTrue(prompt.contains("User said: \"$userUtterance\""))
        assertTrue(prompt.contains("```hermes-device"))

        val expectedActions = listOf(
            "set_timer",
            "set_alarm",
            "set_reminder",
            "open_app",
            "web_search",
            "call",
            "flashlight",
            "cancel_reminders",
        )
        for (action in expectedActions) {
            assertTrue("Prompt should mention $action", prompt.contains(action))
        }
    }

    @Test
    fun promptRequiresTheBlockDespiteANoCodeBlockRule() {
        val prompt = Prompts.build("Set a timer")
        assertTrue(prompt.contains("read by the app and never spoken aloud"))
        assertTrue(prompt.contains("must include it, even if you are told not to use code blocks or markdown"))
    }

    @Test
    fun promptNamesTheIdentifySongToolForLyricQuestions() {
        val prompt = Prompts.build("which song has these lyrics")
        assertTrue(prompt.contains("call the identify_song tool with the words they said"))
        assertTrue(prompt.contains("never guess"))
        // Also present when a screen block is attached.
        assertTrue(Prompts.build("hi", "[Screen context: x]").contains("identify_song"))
    }

    @Test
    fun buildWithoutScreenContextIsByteIdenticalToTheLegacyPrompt() {
        assertEquals(legacyPrompt, Prompts.build("Set a 5 minute pasta timer"))
        assertEquals(legacyPrompt, Prompts.build("Set a 5 minute pasta timer", null))
    }

    @Test
    fun buildWithScreenContextInsertsBlockBeforeUserSaidAndAddsInstruction() {
        val block = "[Screen context: what was on the user's screen just before they opened Hermes Voice — app \"News\" (com.example.news), captured 3s ago. Visible text, top to bottom:]\nHeadline\n[End of screen context. Use it when the user asks about their screen; ignore it otherwise.]"
        val prompt = Prompts.build("what's on my screen?", block)

        // The block sits between the context text and the final User said line, separated by a blank line.
        val blockIndex = prompt.indexOf(block)
        val userSaidIndex = prompt.indexOf("User said: \"what's on my screen?\"")
        assertTrue("block must be present", blockIndex >= 0)
        assertTrue("block must come before User said", blockIndex < userSaidIndex)
        assertTrue(prompt.contains("]\n\n$block\n\nUser said:"))

        // The screen instruction is added to the context text only when a block is passed.
        assertTrue(prompt.contains("never invent screen content when the block is absent"))
        assertTrue(prompt.contains("[Screen context ...] block is present"))
    }

    @Test
    fun nullScreenContextAddsNoScreenInstruction() {
        val prompt = Prompts.build("hello", null)
        assertFalse(prompt.contains("[Screen context ...] block is present"))
        assertFalse(prompt.contains("never invent screen content"))
        assertEquals(Prompts.build("hello"), prompt)
    }
}
