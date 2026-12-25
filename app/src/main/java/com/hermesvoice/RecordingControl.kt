package com.hermesvoice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

/**
 * The user's early Stop for one recording. Create a new one before showing "Listening…" and pass
 * it to the recorder: a Stop tapped before the microphone is open still counts, and one meant for
 * an earlier recording cannot end this one.
 */
class StopToken {
    private val lock = Any()
    private val listeners = ArrayList<() -> Unit>()

    @Volatile
    var isRequested: Boolean = false
        private set

    fun request() {
        val actions = synchronized(lock) {
            if (isRequested) return
            isRequested = true
            listeners.toList().also { listeners.clear() }
        }
        actions.forEach(::runQuietly)
    }

    /** Calls [action] once, on the thread that requests the stop; at once when that already happened. */
    fun onStop(action: () -> Unit) {
        val alreadyRequested = synchronized(lock) {
            if (!isRequested) listeners.add(action)
            isRequested
        }
        if (alreadyRequested) runQuietly(action)
    }

    /** A failing listener must not take down whoever tapped Stop. */
    private fun runQuietly(action: () -> Unit) {
        try {
            action()
        } catch (_: Exception) {
        }
    }
}

/**
 * Calls [stop] as soon as this scope is cancelled, even while its body sits in a blocking read.
 *
 * (`Job.invokeOnCompletion` cannot do this: it runs only after the blocked body has returned.)
 * Cancel the returned job when the body is done; that calls [stop] as well, so it must be safe to
 * call repeatedly. The scope does not complete before [stop] has returned.
 */
internal fun CoroutineScope.stopOnCancel(stop: () -> Unit): Job =
    // Undispatched: a scope cancelled right now must not skip the finally block.
    launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            stop()
        }
    }

/** Lets one recording at a time hold the phone's microphone. */
internal class MicGate(private val waitMs: Long = 1_000L) {
    private val mutex = Mutex()
    private val waiting = AtomicInteger()

    /** Whether a recording is waiting for the microphone. Background listening then lets go of it. */
    val isWanted: Boolean get() = waiting.get() > 0

    /**
     * Runs [record] once the previous recording has let go of the microphone, or returns [busy]
     * when that takes longer than [waitMs].
     */
    suspend fun <T> hold(busy: () -> T, record: suspend () -> T): T {
        val owner = Any()
        try {
            waiting.incrementAndGet()
            try {
                withTimeoutOrNull(waitMs) { mutex.lock(owner) }
            } finally {
                waiting.decrementAndGet()
            }
            // Not the timeout's result: it can fire just after the lock was taken.
            return if (mutex.holdsLock(owner)) record() else busy()
        } finally {
            if (mutex.holdsLock(owner)) mutex.unlock(owner)
        }
    }
}
