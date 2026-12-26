package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenCaptureThrottleTest {
    private val throttle = ScreenCaptureThrottle(throttleMs = 250L)

    @Test
    fun theFirstEventIsImmediate() {
        assertEquals(ScreenCaptureThrottle.Decision.CaptureNow, throttle.onEvent("com.a", 1_000L))
        throttle.onCaptured("com.a", 1_000L)
        assertEquals("com.a", throttle.lastPackage)
    }

    @Test
    fun theSamePackageInsideTheWindowSchedulesATrailingCapture() {
        throttle.onCaptured("com.a", 1_000L)
        assertEquals(ScreenCaptureThrottle.Decision.ScheduleTrailing, throttle.onEvent("com.a", 1_100L))
        assertTrue(throttle.hasPending)
        assertEquals("com.a", throttle.takePending())
        assertFalse(throttle.hasPending)
        assertNull(throttle.takePending())
    }

    @Test
    fun theSamePackageAfterTheWindowIsImmediateAgain() {
        throttle.onCaptured("com.a", 1_000L)
        assertEquals(ScreenCaptureThrottle.Decision.CaptureNow, throttle.onEvent("com.a", 1_250L))
        assertEquals(ScreenCaptureThrottle.Decision.CaptureNow, throttle.onEvent("com.a", 2_000L))
    }

    @Test
    fun aDifferentPackageIsImmediateAndThePendingCaptureGoesStale() {
        throttle.onCaptured("com.a", 1_000L)
        assertEquals(ScreenCaptureThrottle.Decision.ScheduleTrailing, throttle.onEvent("com.a", 1_100L))
        assertEquals(ScreenCaptureThrottle.Decision.CaptureNow, throttle.onEvent("com.b", 1_150L))
        throttle.onCaptured("com.b", 1_150L)
        assertNull("cleared by the capture", throttle.takePending())
        // And the old package's window is measured from its own last capture.
        assertEquals(ScreenCaptureThrottle.Decision.CaptureNow, throttle.onEvent("com.a", 1_200L))
    }

    @Test
    fun throttledEventsCoalesceIntoOnePendingCapture() {
        throttle.onCaptured("com.a", 1_000L)
        assertEquals(ScreenCaptureThrottle.Decision.ScheduleTrailing, throttle.onEvent("com.a", 1_050L))
        assertEquals(ScreenCaptureThrottle.Decision.Ignore, throttle.onEvent("com.a", 1_100L))
        assertEquals(ScreenCaptureThrottle.Decision.Ignore, throttle.onEvent("com.a", 1_200L))
        assertEquals("com.a", throttle.takePending())
    }

    @Test
    fun aCaptureClearsThePendingOneForItsPackage() {
        throttle.onCaptured("com.a", 1_000L)
        throttle.onEvent("com.a", 1_050L)
        throttle.onCaptured("com.a", 1_300L) // the trailing capture ran
        assertFalse(throttle.hasPending)
        // The window now counts from the trailing capture.
        assertEquals(ScreenCaptureThrottle.Decision.ScheduleTrailing, throttle.onEvent("com.a", 1_400L))
    }

    @Test
    fun resetOnDisconnectForgetsEverything() {
        throttle.onCaptured("com.a", 1_000L)
        throttle.onEvent("com.a", 1_050L)
        throttle.reset()
        assertNull(throttle.lastPackage)
        assertFalse(throttle.hasPending)
        assertEquals(ScreenCaptureThrottle.Decision.CaptureNow, throttle.onEvent("com.a", 1_100L))
        assertEquals(ScreenCaptureThrottle.Decision.CaptureNow, throttle.onEvent("com.b", 1_100L))
    }

    @Test
    fun clearPendingDropsOnlyTheTrailingCapture() {
        throttle.onCaptured("com.a", 1_000L)
        throttle.onEvent("com.a", 1_050L)
        throttle.clearPending()
        assertFalse(throttle.hasPending)
        assertEquals("com.a", throttle.lastPackage)
        assertEquals(ScreenCaptureThrottle.Decision.ScheduleTrailing, throttle.onEvent("com.a", 1_100L))
    }
}
