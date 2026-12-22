package com.hermesvoice

import org.junit.Assert.assertTrue
import org.junit.Test

class PromptsTest {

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
}
