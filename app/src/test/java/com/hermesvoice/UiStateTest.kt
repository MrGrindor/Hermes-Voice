package com.hermesvoice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiStateTest {

    @Test
    fun onlyAnExchangeAfterTheAssistLaunchCountsForAutoClose() {
        assertFalse(UiState().atAssistLaunch().hasExchangeSinceAssistLaunch)
        val earlier = UiState(completedExchangeSeq = 3)
        val launched = earlier.atAssistLaunch()
        assertFalse(launched.hasExchangeSinceAssistLaunch)
        val answered = launched.copy(completedExchangeSeq = 4)
        assertTrue(answered.hasExchangeSinceAssistLaunch)
        assertFalse("launched again", answered.atAssistLaunch().hasExchangeSinceAssistLaunch)
    }
}
