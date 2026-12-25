package com.hermesvoice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeDispatchTest {
    @Test
    fun aNonceWorksExactlyOnce() {
        val nonce = WakeDispatch.issue()
        assertTrue(WakeDispatch.consume(nonce))
        assertFalse(WakeDispatch.consume(nonce))
    }

    @Test
    fun aWrongNonceIsRejectedAndLeavesTheRealOneValid() {
        val nonce = WakeDispatch.issue()
        assertFalse(WakeDispatch.consume(nonce + 1))
        assertTrue(WakeDispatch.consume(nonce))
    }

    @Test
    fun aNewNonceInvalidatesTheOldOne() {
        val old = WakeDispatch.issue()
        val new = WakeDispatch.issue()
        assertNotEquals(old, new)
        assertFalse(WakeDispatch.consume(old))
        assertTrue(WakeDispatch.consume(new))
    }

    @Test
    fun aMissingNonceIsNeverAccepted() {
        assertFalse(WakeDispatch.consume(0L)) // what an intent without the extra reads as
        WakeDispatch.consume(WakeDispatch.issue())
        assertFalse(WakeDispatch.consume(0L)) // also with nothing pending
    }
}
