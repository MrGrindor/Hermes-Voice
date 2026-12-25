package com.hermesvoice

/**
 * Process-wide holder of the latest [ScreenSnapshot], written by [HermesScreenService] and read when
 * a request is built. The snapshot lives in memory only: never in files, prefs, logs or notifications.
 */
object ScreenContext {
    @Volatile
    private var snapshot: ScreenSnapshot? = null

    fun update(newSnapshot: ScreenSnapshot) {
        snapshot = newSnapshot
    }

    fun current(): ScreenSnapshot? = snapshot

    fun clear() {
        snapshot = null
    }

    /**
     * The formatted prompt block for the latest snapshot, but only when the user opted in, the
     * accessibility service is connected and the snapshot is fresh and non-empty.
     */
    fun blockForPrompt(nowRealtimeMs: Long, enabled: Boolean, serviceActive: Boolean): String? {
        if (!enabled || !serviceActive) return null
        val current = snapshot ?: return null
        return ScreenContextFormat.block(current, nowRealtimeMs)
    }
}
