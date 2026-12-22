package com.hermesvoice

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
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("Please, DeLeTe!"))
        assertTrue(DeviceActionGuards.isExplicitCancelRequest("  STOP  "))
    }
}
