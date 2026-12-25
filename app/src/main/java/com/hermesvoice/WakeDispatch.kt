package com.hermesvoice

import java.security.SecureRandom

/**
 * One-shot tokens that prove a wake launch of the exported [MainActivity] came from this process:
 * another app can send the same intent, but cannot know the nonce. Only the latest one counts, once.
 */
internal object WakeDispatch {
    /** What an intent without a nonce reads as; never issued. */
    private const val NONE = 0L

    private val random = SecureRandom()
    private var pending = NONE

    /** Invalidates the nonce issued before. */
    @Synchronized
    fun issue(): Long {
        val previous = pending
        do {
            pending = random.nextLong()
        } while (pending == NONE || pending == previous)
        return pending
    }

    /** True at most once, and only for the latest nonce. A wrong guess leaves that one valid. */
    @Synchronized
    fun consume(nonce: Long): Boolean {
        if (nonce == NONE || nonce != pending) return false
        pending = NONE
        return true
    }
}
