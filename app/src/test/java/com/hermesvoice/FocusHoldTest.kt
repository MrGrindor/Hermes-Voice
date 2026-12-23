package com.hermesvoice

import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.concurrent.thread

class FocusHoldTest {
    private class FakeRequester : FocusRequester {
        var requests = 0
        var abandons = 0
        lateinit var change: (Int) -> Unit

        override fun request(onChange: (Int) -> Unit) {
            requests++
            change = onChange
        }

        override fun abandon() {
            abandons++
        }
    }

    private val requester = FakeRequester()
    private val focus = FocusHold(requester)
    private var lost = 0

    @Test
    fun everyExitPathMayReleaseButFocusIsGivenBackOnce() {
        focus.acquire { lost++ }
        focus.release()
        focus.release()
        assertEquals(1, requester.requests)
        assertEquals(1, requester.abandons)
    }

    @Test
    fun releasingWithoutFocusAbandonsNothing() {
        focus.release()
        assertEquals(0, requester.abandons)
    }

    @Test
    fun losingFocusIsReportedOnceAndNotFought() {
        focus.acquire { lost++; focus.release() }
        requester.change(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        requester.change(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(1, lost)
        assertEquals(1, requester.requests)
        assertEquals(1, requester.abandons)
    }

    @Test
    fun duckingAndRegainingAreNotLosses() {
        focus.acquire { lost++ }
        requester.change(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)
        requester.change(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(0, lost)
    }

    @Test
    fun aLossArrivingAfterReleaseIsIgnored() {
        focus.acquire { lost++ }
        focus.release()
        requester.change(AudioManager.AUDIOFOCUS_LOSS)
        assertEquals(0, lost)
    }

    @Test
    fun aHoldReleasedBeforeAcquiringNeverRequestsFocus() {
        focus.release()
        focus.acquire { lost++ }
        assertEquals(0, requester.requests)
        assertEquals(0, requester.abandons)
    }

    @Test
    fun aReleaseDuringTheRequestGivesFocusBackAfterwards() {
        val events = ArrayList<String>()
        lateinit var hold: FocusHold
        hold = FocusHold(object : FocusRequester {
            override fun request(onChange: (Int) -> Unit) {
                events.add("request")
                // From another thread, as when a cancelled turn releases what is just being acquired.
                thread { hold.release() }.join()
                events.add("granted")
                onChange(AudioManager.AUDIOFOCUS_LOSS)
            }

            override fun abandon() {
                events.add("abandon")
            }
        })
        hold.acquire { lost++ }
        hold.release()
        assertEquals(listOf("request", "granted", "abandon"), events)
        assertEquals(0, lost)
    }
}
