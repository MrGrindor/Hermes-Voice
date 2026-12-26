package com.hermesvoice

/**
 * The screen-context throttle, pure and time-injected: at most one capture per [throttleMs] per
 * package, always the first event after a package change, and one trailing capture per burst of
 * throttled events so the snapshot ends up being the settled screen rather than a half-loaded one
 * mid-scroll. Nothing here touches Android; the caller runs the decisions.
 */
internal class ScreenCaptureThrottle(private val throttleMs: Long) {
    enum class Decision {
        /** Capture now: first event of this package, or the window has elapsed. */
        CaptureNow,

        /** Inside the window: schedule one trailing capture (coalesced into the pending one). */
        ScheduleTrailing,

        /** A trailing capture for this package is already pending; this event adds nothing. */
        Ignore,
    }

    /** Package of the last capture; null before the first one. */
    var lastPackage: String? = null
        private set
    private var lastCaptureAtMs = 0L
    private var pendingPackage: String? = null

    val hasPending: Boolean get() = pendingPackage != null

    /**
     * What to do with an event of [packageName] at [nowMs]. Records the pending trailing capture
     * for [Decision.ScheduleTrailing]; a capture itself is only recorded by [onCaptured].
     */
    fun onEvent(packageName: String, nowMs: Long): Decision {
        if (packageName != lastPackage) return Decision.CaptureNow
        if (nowMs - lastCaptureAtMs >= throttleMs) return Decision.CaptureNow
        if (pendingPackage == packageName) return Decision.Ignore
        pendingPackage = packageName
        return Decision.ScheduleTrailing
    }

    /** The pending trailing capture, once — the caller runs it (or drops it via [clearPending]). */
    fun takePending(): String? {
        val p = pendingPackage
        pendingPackage = null
        return p
    }

    fun clearPending() {
        pendingPackage = null
    }

    /** Records that [packageName] was captured at [nowMs]; any pending capture is now stale. */
    fun onCaptured(packageName: String, nowMs: Long) {
        lastPackage = packageName
        lastCaptureAtMs = nowMs
        pendingPackage = null
    }

    /** The service disconnected: nothing is remembered and no trailing capture survives. */
    fun reset() {
        lastPackage = null
        lastCaptureAtMs = 0L
        pendingPackage = null
    }
}
