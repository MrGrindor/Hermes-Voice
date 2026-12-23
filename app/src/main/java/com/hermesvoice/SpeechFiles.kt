package com.hermesvoice

import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Name prefixes of fetched reply audio in the cache directory. */
internal const val PHONE_SPEECH_PREFIX = "tts_"
internal const val CAR_SPEECH_PREFIX = "cartts_"

/**
 * The fetched reply audio of one turn, until playback takes it over (and deletes it). Whoever fetches
 * calls [discard] in a `finally`, so a turn cancelled in between leaves nothing in the cache.
 */
internal class PendingSpeechFile {
    private val pending = AtomicReference<File?>(null)

    /** Replaces earlier [prefix] files in [cacheDir] with one holding [audio]. Blocking. */
    fun write(cacheDir: File, prefix: String, audio: TtsAudio) {
        speechFiles(cacheDir, prefix).forEach { it.delete() }
        val file = File(cacheDir, "$prefix${System.currentTimeMillis()}.${audio.extension}")
        // Registered first: a write that fails half-way is cleaned up too.
        pending.getAndSet(file)?.delete()
        file.writeBytes(audio.bytes)
    }

    /** Hands the file, if there is one, to the caller, who has to delete it. */
    fun take(): File? = pending.getAndSet(null)

    fun discard() {
        take()?.delete()
    }
}

/** Deletes reply audio that an earlier process left behind; files from [beforeMs] on are in use. */
internal fun deleteStaleSpeechFiles(cacheDir: File, beforeMs: Long) {
    for (prefix in listOf(PHONE_SPEECH_PREFIX, CAR_SPEECH_PREFIX)) {
        speechFiles(cacheDir, prefix).filter { it.lastModified() < beforeMs }.forEach { it.delete() }
    }
}

private fun speechFiles(cacheDir: File, prefix: String): List<File> =
    cacheDir.listFiles { file -> file.name.startsWith(prefix) }?.toList().orEmpty()
