package com.hermesvoice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The user's early Stop for one recording. Create a new one before showing "Listening…" and pass
 * it to the recorder: a Stop tapped before the microphone is open still counts, and one meant for
 * an earlier recording cannot end this one.
 */
class StopToken {
    private val requested = AtomicBoolean(false)

    val isRequested: Boolean get() = requested.get()

    fun request() {
        requested.set(true)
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

    /**
     * Runs [record] once the previous recording has let go of the microphone, or returns [busy]
     * when that takes longer than [waitMs].
     */
    suspend fun <T> hold(busy: () -> T, record: suspend () -> T): T {
        val owner = Any()
        try {
            withTimeoutOrNull(waitMs) { mutex.lock(owner) }
            // Not the timeout's result: it can fire just after the lock was taken.
            return if (mutex.holdsLock(owner)) record() else busy()
        } finally {
            if (mutex.holdsLock(owner)) mutex.unlock(owner)
        }
    }
}
