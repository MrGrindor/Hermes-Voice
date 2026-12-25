package com.hermesvoice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

@OptIn(ExperimentalCoroutinesApi::class)
class RecordingControlTest {

    @Test
    fun aStopRequestedBeforeRecordingStillCounts() {
        val stop = StopToken()
        assertFalse(stop.isRequested)
        stop.request()
        assertTrue(stop.isRequested)
    }

    @Test
    fun aStopOnlyEndsItsOwnRecording() {
        val first = StopToken()
        val second = StopToken()
        first.request()
        assertFalse(second.isRequested)
    }

    @Test
    fun aStopListenerIsCalledOnceOnRequest() {
        val stop = StopToken()
        var calls = 0
        stop.onStop { calls++ }
        assertEquals(0, calls)
        stop.request()
        assertEquals(1, calls)
        stop.request()
        assertEquals(1, calls)
    }

    @Test
    fun aListenerAddedAfterTheRequestIsCalledAtOnce() {
        val stop = StopToken()
        stop.request()
        var calls = 0
        stop.onStop { calls++ }
        assertEquals(1, calls)
        stop.request()
        assertEquals(1, calls)
    }

    @Test
    fun eachRegistrationFiresOnceEvenForTheSameAction() {
        val stop = StopToken()
        var calls = 0
        val action: () -> Unit = { calls++ }
        stop.onStop(action)
        stop.onStop(action)
        stop.request()
        stop.request()
        assertEquals(2, calls)
    }

    @Test
    fun aFailingListenerReachesNeitherTheCallerNorTheOthers() {
        val stop = StopToken()
        var called = false
        stop.onStop { error("host gone") }
        stop.onStop { called = true }
        stop.request()
        assertTrue(called)
        assertTrue(stop.isRequested)
    }

    @Test
    fun cancellingUnblocksABlockedRead() = runBlocking {
        val reading = CompletableDeferred<Unit>()
        val stopped = CountDownLatch(1)
        val recording = launch(Dispatchers.IO) {
            coroutineScope {
                val watch = stopOnCancel(stopped::countDown)
                reading.complete(Unit)
                stopped.await() // like read(): blocks the thread and ignores cancellation
                watch.cancel()
            }
        }
        reading.await()
        withTimeout(10_000) { recording.cancelAndJoin() }
    }

    @Test
    fun aScopeCancelledBeforeTheWatchStartsIsStopped() = runTest {
        var stopped = false
        launch {
            cancel()
            stopOnCancel { stopped = true }
            assertTrue(stopped) // at once: a read started now must not block
        }
    }

    @Test
    fun aRecordingWaitsForThePreviousOneToReleaseTheMicrophone() = runTest {
        val gate = MicGate(waitMs = 1_000)
        val release = CompletableDeferred<Unit>()
        val first = launch { gate.hold(busy = { }) { release.await() } }
        runCurrent()
        val second = async { gate.hold(busy = { "busy" }) { "recorded" } }
        runCurrent()
        assertFalse(second.isCompleted)
        release.complete(Unit)
        assertEquals("recorded", second.await())
        first.join()
    }

    @Test
    fun aMicrophoneThatStaysTakenIsReportedAsBusyAndNotReleased() = runTest {
        val gate = MicGate(waitMs = 1_000)
        val first = launch { gate.hold(busy = { }) { awaitCancellation() } }
        runCurrent()
        assertEquals("busy", gate.hold(busy = { "busy" }) { "recorded" })
        assertEquals("busy", gate.hold(busy = { "busy" }) { "recorded" })
        first.cancelAndJoin()
        assertEquals("recorded", gate.hold(busy = { "busy" }) { "recorded" })
    }

    @Test
    fun cancellingAWaitingRecordingLeavesTheGateUsable() = runTest {
        val gate = MicGate(waitMs = 1_000)
        val first = launch { gate.hold(busy = { }) { awaitCancellation() } }
        val waiting = launch { gate.hold(busy = { }) { } }
        runCurrent()
        waiting.cancelAndJoin()
        first.cancelAndJoin()
        assertEquals("recorded", gate.hold(busy = { "busy" }) { "recorded" })
    }

    @Test
    fun theGateTellsWhetherARecordingIsWaiting() = runTest {
        val gate = MicGate(waitMs = 1_000)
        val holder = launch { gate.hold(busy = { }) { awaitCancellation() } }
        runCurrent()
        assertFalse(gate.isWanted)
        val gaveUp = async { gate.hold(busy = { "busy" }) { "recorded" } }
        val cancelled = launch { gate.hold(busy = { }) { } }
        runCurrent()
        assertTrue(gate.isWanted)
        cancelled.cancelAndJoin()
        assertTrue(gate.isWanted)
        assertEquals("busy", gaveUp.await())
        assertFalse(gate.isWanted)
        holder.cancelAndJoin()
    }
}
