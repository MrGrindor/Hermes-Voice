package com.hermesvoice

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationLoopTest {

    private fun shouldContinue(
        enabled: Boolean = true,
        spoken: Boolean = true,
        completed: Boolean = true,
        ended: Boolean = false,
        configured: Boolean = true,
    ) = ConversationLoop.shouldContinueAfterTurn(enabled, spoken, completed, ended, configured)

    @Test
    fun everyEndPhraseMatches() {
        for (phrase in listOf(
            "stop", "stop listening", "end conversation", "end the conversation", "that's all", "that's it",
            "goodbye", "good bye", "bye", "never mind", "nevermind",
        )) {
            assertTrue(phrase, ConversationLoop.isEndPhrase(phrase))
        }
    }

    @Test
    fun caseWhitespaceAndTrailingPunctuationDoNotMatter() {
        for (text in listOf(
            "Stop.", "STOP!", " stop ", "stop?!", "Stop, ", "stop .", "Stop\n", "Stop   listening.",
            "End\tthe  conversation", "That's all.", "Good  Bye!", "Never mind...",
            "That\u2019s all.", "THAT\u2019S IT!",
        )) {
            assertTrue(text, ConversationLoop.isEndPhrase(text))
        }
    }

    @Test
    fun anythingElseIsANormalTurn() {
        for (text in listOf(
            "", "   ", "...", "stop the timer", "set a timer for 5 minutes", "don't stop",
            "stop listening to music", "please stop", "stop stop", "stop, listening", ".stop", "stopp",
            "that's all I need to know about Rome", "say goodbye to Anna", "goodbye yellow brick road",
            "never mind the weather", "is that it",
        )) {
            assertFalse(text, ConversationLoop.isEndPhrase(text))
        }
    }

    @Test
    fun aCompletedSpokenTurnContinues() {
        assertTrue(shouldContinue())
    }

    @Test
    fun doesNotContinueWhenTheSettingIsOff() {
        assertFalse(shouldContinue(enabled = false))
    }

    @Test
    fun doesNotContinueAfterATypedTurn() {
        assertFalse(shouldContinue(spoken = false))
    }

    @Test
    fun doesNotContinueAfterAFailedDroppedOrCancelledTurn() {
        assertFalse(shouldContinue(completed = false))
    }

    @Test
    fun doesNotContinueAfterInterruptedSpeech() {
        // runAgentTurn reports interrupted speech as completed = false (see VoiceViewModel).
        assertFalse(shouldContinue(completed = false))
    }

    @Test
    fun doesNotContinueOnceTheUserEndedIt() {
        assertFalse(shouldContinue(ended = true))
    }

    @Test
    fun doesNotContinueWithoutASignIn() {
        assertFalse(shouldContinue(configured = false))
    }
}
