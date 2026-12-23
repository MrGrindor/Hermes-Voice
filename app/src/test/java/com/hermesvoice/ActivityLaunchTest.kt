package com.hermesvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActivityLaunchTest {
    private val texts = LaunchTexts("open Spotify", done = "Opened Spotify", failed = "Couldn't find an app called Spotify")
    private var launches = 0
    private var offers = 0

    private fun run(visible: Boolean, launches: Boolean = true, offered: Boolean = true) = launchOrOffer(
        texts,
        visible,
        launch = { this.launches++; launches },
        offer = { offers++; offered },
    )

    @Test
    fun aVisibleAppLaunchesDirectly() {
        assertEquals(ActionResult("Opened Spotify", done = true), run(visible = true))
        assertEquals(0, offers)
    }

    @Test
    fun aFailedLaunchIsNotReportedAsDone() {
        assertEquals(ActionResult(texts.failed, done = false), run(visible = true, launches = false))
    }

    @Test
    fun inTheBackgroundNothingIsLaunchedAndTheUserIsToldToTap() {
        assertEquals(
            ActionResult("Open the phone and tap the notification to open Spotify", done = false),
            run(visible = false),
        )
        assertEquals(0, launches)
        assertEquals(1, offers)
    }

    @Test
    fun withoutNotificationsTheResultDoesNotMentionOneToTap() {
        assertEquals(
            ActionResult("Open Hermes Voice on the phone to open Spotify · notifications off", done = false),
            run(visible = false, offered = false),
        )
        assertEquals(0, launches)
    }

    @Test
    fun theAppStaysVisibleWhileOneActivityReplacesAnother() {
        val activities = StartedCount()
        assertFalse(activities.any)
        activities.started()
        activities.started()
        activities.stopped()
        assertTrue(activities.any)
        activities.stopped()
        assertFalse(activities.any)
    }
}
