package com.hermesvoice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log

/** The system side of one audio focus request. */
internal interface FocusRequester {
    /** [onChange] gets the `AudioManager.AUDIOFOCUS_*` changes for as long as the focus is held. */
    fun request(onChange: (Int) -> Unit)
    fun abandon()
}

/**
 * Audio focus for one recording or one reply: requested at most once, given back exactly once, and
 * silent after that. Losing focus to another app calls `onLost` once; the owner then stops and
 * releases instead of asking again.
 */
internal class FocusHold(private val requester: FocusRequester) {
    private val lock = Any()
    private var acquired = false

    /** [FocusRequester.request] has returned, so there is something to give back. */
    private var requested = false
    private var released = false
    private var onLost: (() -> Unit)? = null

    fun acquire(onLost: () -> Unit) {
        synchronized(lock) {
            if (acquired || released) return
            acquired = true
            this.onLost = onLost
        }
        try {
            requester.request(::onChange)
        } finally {
            val releasedMeanwhile = synchronized(lock) {
                requested = true
                released
            }
            if (releasedMeanwhile) requester.abandon()
        }
    }

    /** Final, even before [acquire]. While the request is in flight, [acquire] gives it back. */
    fun release() {
        synchronized(lock) {
            if (released) return
            released = true
            onLost = null
            if (!requested) return
        }
        requester.abandon()
    }

    private fun onChange(change: Int) {
        if (!isLoss(change)) return
        val callback = synchronized(lock) { onLost.also { onLost = null } }
        callback?.invoke()
    }

    companion object {
        /** Being asked to duck is not a loss: speech goes on. */
        fun isLoss(change: Int): Boolean =
            change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT

        /** Silences other apps while the phone's microphone records. */
        fun forRecording(context: Context): FocusHold =
            system(context, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)

        /** Ducks other apps while a reply is spoken. */
        fun forSpeech(context: Context): FocusHold =
            system(context, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)

        private fun system(context: Context, gain: Int) = FocusHold(
            SystemFocusRequester(context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager, gain),
        )
    }
}

/**
 * Best effort: when the system refuses (e.g. during a call) or fails, recording and speech still go
 * on, just without quieting other apps - the same as in the car.
 */
private class SystemFocusRequester(
    private val audioManager: AudioManager?,
    private val gain: Int,
) : FocusRequester {
    @Volatile
    private var request: AudioFocusRequest? = null

    override fun request(onChange: (Int) -> Unit) {
        val focusRequest = AudioFocusRequest.Builder(gain)
            .setAudioAttributes(ASSISTANT_SPEECH)
            // An object of its own per request: the system tells requests apart by their listener.
            .setOnAudioFocusChangeListener(object : AudioManager.OnAudioFocusChangeListener {
                override fun onAudioFocusChange(focusChange: Int) = onChange(focusChange)
            })
            .build()
        request = focusRequest
        try {
            val result = audioManager?.requestAudioFocus(focusRequest)
            if (result != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                Log.w(LOG_TAG, "audio focus not granted ($result)")
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "audio focus request failed: ${describeForLog(e)}")
        }
    }

    override fun abandon() {
        try {
            request?.let { audioManager?.abandonAudioFocusRequest(it) }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "audio focus release failed: ${describeForLog(e)}")
        }
    }
}

/** How the phone app speaks (the car app plays replies as media, see docs/SPEC-car.md). */
internal val ASSISTANT_SPEECH: AudioAttributes
    get() = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANT)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
