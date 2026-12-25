package com.hermesvoice.car

import com.hermesvoice.HermesException
import com.hermesvoice.RecordingResult
import com.hermesvoice.describeForLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CarMicRetryTest {
    private val retry = CarMicRetry()

    @Test
    fun oneRefusalIsRetriedAndTwoInARowGiveUp() {
        assertFalse(retry.givenUp)
        retry.onOutcome(CarMicOutcome.Unavailable)
        assertFalse(retry.givenUp)
        retry.onOutcome(CarMicOutcome.Unavailable)
        assertTrue(retry.givenUp)
    }

    @Test
    fun anyResultStartsTheCountAgain() {
        for (result in listOf(RecordingResult.NoSpeech, RecordingResult.Cancelled, RecordingResult.Error("x"))) {
            retry.onOutcome(CarMicOutcome.Unavailable)
            retry.onOutcome(CarMicOutcome.Result(result))
            retry.onOutcome(CarMicOutcome.Unavailable)
            assertFalse("$result", retry.givenUp)
            retry.reset()
        }
    }

    @Test
    fun resetAllowsAnotherTry() {
        repeat(2) { retry.onOutcome(CarMicOutcome.Unavailable) }
        retry.reset()
        assertFalse(retry.givenUp)
    }

    @Test
    fun logsNameTheFailureButNeverItsMessage() {
        assertEquals("HermesException", describeForLog(HermesException("Could not reach server: Unable to resolve host \"me.ts.net\"")))
        assertEquals("HermesException: HTTP 503", describeForLog(HermesException("Speech for https://me.ts.net\nfailed (HTTP 503)")))
        assertEquals("IOException", describeForLog(IOException()))
        assertEquals("IOException", describeForLog(IOException("HTTP 12345")))
    }
}
