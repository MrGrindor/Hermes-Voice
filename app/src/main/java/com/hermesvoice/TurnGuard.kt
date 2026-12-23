package com.hermesvoice

import java.util.concurrent.atomic.AtomicLong

/** Why the reply of a finished turn must not be acted on or spoken; [message] is shown instead. */
internal enum class TurnDrop(val message: String) {
    SignedOut("Signed out — reply dropped"),
    NewConversation("New conversation started — reply dropped"),
}

/**
 * Notices that the user signed out, changed the server or started a new conversation while a turn
 * was running. Create it right before the turn, and pass [onSessionSaved] to the turn: storing its
 * own session id changes the session generation too, and must not count.
 */
internal class TurnGuard(private val settings: SettingsStore) {
    private val authGeneration = settings.authGeneration()
    private val sessionGeneration = AtomicLong(settings.sessionGeneration())

    fun onSessionSaved() {
        sessionGeneration.incrementAndGet()
    }

    /** Null while the turn still belongs to the current sign-in and conversation. */
    fun check(): TurnDrop? = when {
        settings.authGeneration() != authGeneration -> TurnDrop.SignedOut
        settings.sessionGeneration() != sessionGeneration.get() -> TurnDrop.NewConversation
        else -> null
    }
}
