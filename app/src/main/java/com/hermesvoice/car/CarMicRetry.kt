package com.hermesvoice.car

/**
 * Whether the car's microphone is worth another try. A host without one and a host that refused just
 * this once (e.g. before our screen was showing) both come back as [CarMicOutcome.Unavailable], so
 * only [maxFailures] of those in a row count as "no car microphone".
 */
internal class CarMicRetry(private val maxFailures: Int = 2) {
    private var failures = 0

    val givenUp: Boolean get() = failures >= maxFailures

    fun onOutcome(outcome: CarMicOutcome) {
        when (outcome) {
            CarMicOutcome.Unavailable -> failures++
            is CarMicOutcome.Result -> reset()
        }
    }

    fun reset() {
        failures = 0
    }
}
