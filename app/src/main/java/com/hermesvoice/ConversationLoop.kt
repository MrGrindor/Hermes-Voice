package com.hermesvoice

/** Pure rules of Conversation mode (listening again after each reply); no Android types. */
internal object ConversationLoop {
    private val END_PHRASES = setOf(
        "stop",
        "stop listening",
        "end conversation",
        "end the conversation",
        "that's all",
        "that's it",
        "goodbye",
        "good bye",
        "bye",
        "never mind",
        "nevermind",
    )
    private val WHITESPACE = Regex("\\s+")

    /** Only a whole utterance ends the conversation: "stop the timer" is a request for the agent. */
    fun isEndPhrase(text: String): Boolean {
        val normalized = text
            .trimEnd { it.isWhitespace() || it in ".!?," }
            .trimStart()
            .lowercase()
            // Speech-to-text may use typographic apostrophes ("that’s all").
            .replace('\u2019', '\'')
            .replace('\u2018', '\'')
            .replace(WHITESPACE, " ")
        return normalized in END_PHRASES
    }

    /**
     * Whether to listen again after a turn. [completed] is false for one that failed, was dropped
     * ([TurnDrop]) or was cancelled; [ended] is true once the user tapped Stop or left the card
     * during the turn. A reply that was not spoken aloud makes no difference.
     */
    fun shouldContinueAfterTurn(
        enabled: Boolean,
        spoken: Boolean,
        completed: Boolean,
        ended: Boolean,
        configured: Boolean,
    ): Boolean = enabled && spoken && completed && !ended && configured
}
