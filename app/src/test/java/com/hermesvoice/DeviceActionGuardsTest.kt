package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceActionGuardsTest {

    @Test
    fun acceptsExplicitCancelPhrases() {
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("cancel my reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("Clear all reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("delete reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("stop my reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("remove my reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("wipe reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("reset all reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("dismiss my reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("forget my reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("cancel all reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("Can you please delete every one of my old reminders?"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("cancel my timers and reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("cancel the reminder"))
    }

    @Test
    fun rejectsCancellingSomethingElse() {
        for (text in listOf(
            "Remind me to cancel my gym membership",
            "Set a reminder to cancel my gym membership",
            "Remind me to clear my reminders list",
            "Stop the timer and set a reminder",
            "Cancel the timer. What reminders do I have?",
            "cancel my gym membership",
            "delete",
        )) {
            assertFalse(text, DeviceActionGuards.isExplicitCancelRequest(text))
        }
    }

    @Test
    fun rejectsNegatedCancelRequests() {
        for (text in listOf(
            "don't cancel my reminders",
            "never clear my reminders",
            "do not delete my reminders",
            "Don't cancel my reminders!",
            "Do NOT delete my reminders",
            "please never wipe my reminders",
        )) {
            assertFalse(text, DeviceActionGuards.isExplicitCancelRequest(text))
        }
    }

    @Test
    fun rejectsInterrogativeCancelRequests() {
        for (text in listOf(
            "should I cancel my reminders?",
            "can you cancel my reminders?",
            "could you clear my reminders?",
            "would you delete my reminders?",
            "should we wipe all my reminders?",
        )) {
            assertFalse(text, DeviceActionGuards.isExplicitCancelRequest(text))
        }
    }

    @Test
    fun stillAcceptsPlainCancelRequests() {
        for (text in listOf(
            "cancel my reminders",
            "clear all my reminders",
            "please delete my reminders",
            "wipe reminders",
        )) {
            assertTrue(text, DeviceActionGuards.isExplicitCancelRequest(text))
        }
    }

    @Test
    fun likePatternTakesTheNameLiterally() {
        assertEquals("Anna O'Neil", escapeLike("Anna O'Neil"))
        assertEquals("100\\% a\\_b\\\\c", escapeLike("100% a_b\\c"))
    }

    @Test
    fun rejectsNonExplicitUtterances() {
        assertFalse(DeviceActionGuards.isExplicitCancelRequest("what reminders do I have"))
        assertFalse(DeviceActionGuards.isExplicitCancelRequest("set a timer"))
        assertFalse(DeviceActionGuards.isExplicitCancelRequest("remind me to call mom"))
        assertFalse(DeviceActionGuards.isExplicitCancelRequest("open desktop settings"))
        assertFalse(DeviceActionGuards.isExplicitCancelRequest(""))
        assertFalse(DeviceActionGuards.isExplicitCancelRequest("   "))
    }

    @Test
    fun toleratesCaseAndWhitespace() {
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("   CANCEL my reminders  "))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("\tClear\nall reminders"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("Please, DeLeTe my\n reminders!"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("  STOP  reminders "))
    }
}
