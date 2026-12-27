package com.hermesvoice

import android.view.KeyEvent
import java.util.Locale

/**
 * Pure part of the `media_control` phone action (unit-testable without Android framework — the
 * `KeyEvent.KEYCODE_MEDIA_*` constants are compile-time ints): which transport command an action's
 * `action` argument names, which media key code it maps to, and the result chip label.
 */
object MediaControl {
    enum class Command {
        PLAY,
        PAUSE,
        TOGGLE,
        NEXT,
        PREVIOUS,
        STOP,
    }

    /** Normalises [raw] with `trim().lowercase(Locale.US)`; null for anything unknown. */
    fun parse(raw: String?): Command? = when (raw?.trim()?.lowercase(Locale.US)) {
        "play" -> Command.PLAY
        "pause" -> Command.PAUSE
        "toggle" -> Command.TOGGLE
        "next" -> Command.NEXT
        "previous" -> Command.PREVIOUS
        "stop" -> Command.STOP
        else -> null
    }

    fun keyCode(command: Command): Int = when (command) {
        Command.PLAY -> KeyEvent.KEYCODE_MEDIA_PLAY
        Command.PAUSE -> KeyEvent.KEYCODE_MEDIA_PAUSE
        Command.TOGGLE -> KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
        Command.NEXT -> KeyEvent.KEYCODE_MEDIA_NEXT
        Command.PREVIOUS -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
        Command.STOP -> KeyEvent.KEYCODE_MEDIA_STOP
    }

    /** The result chip shown when the key was dispatched. */
    fun label(command: Command): String = when (command) {
        Command.PLAY -> "Playing"
        Command.PAUSE -> "Paused"
        Command.TOGGLE -> "Play/pause"
        Command.NEXT -> "Next track"
        Command.PREVIOUS -> "Previous track"
        Command.STOP -> "Stopped"
    }
}
