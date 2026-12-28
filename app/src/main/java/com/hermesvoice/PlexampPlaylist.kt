package com.hermesvoice

import android.content.ComponentName
import android.content.Context
import android.os.Looper
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Plexamp's package, the only app `play_playlist` targets. */
internal const val PLEXAMP_PACKAGE = "tv.plex.labs.plexamp"

private const val PLEXAMP_LIBRARY_SERVICE = "tv.plex.labs.plexamp.media.PlexampMediaLibraryService"

/** What matters of one search result; the Media3 classes themselves do not work in JVM tests. */
internal data class PlaylistCandidate(
    val title: String?,
    val mediaType: Int?,
    val mediaId: String,
    val browsable: Boolean?,
    val playable: Boolean?,
)

/** Index of the playlist called exactly [name] (ignoring case and outer spaces), or null: never a near match. */
internal fun pickPlaylist(candidates: List<PlaylistCandidate>, name: String): Int? {
    val wanted = name.trim()
    if (wanted.isEmpty()) return null
    return candidates.indexOfFirst {
        it.mediaType == MediaMetadata.MEDIA_TYPE_PLAYLIST && it.title?.trim().equals(wanted, ignoreCase = true)
    }.takeIf { it >= 0 }
}

internal data class PlaylistPlayback(val state: Int, val hasError: Boolean, val isPlaying: Boolean)

/** One connection to a media library. [release] is always called, also when [connect] did not finish. */
internal interface PlaylistSession {
    suspend fun connect()

    /** The results known for [query] right now; empty while the library is still warming up. */
    suspend fun search(query: String): List<PlaylistCandidate>

    /** Plays the result at [index] of the last non-empty [search]. */
    suspend fun play(index: Int)

    suspend fun playback(): PlaylistPlayback

    /** Disconnects, which leaves the playback running. */
    suspend fun release()
}

/** Why the playlist was not played; [word] is for the log. */
internal enum class PlaylistFallback(val word: String) {
    CONNECT("connect"),
    NO_RESULTS("no_results"),
    NO_MATCH("no_match"),
    NOT_STARTED("not_started"),
    TIMEOUT("timeout"),
}

/** [fallback] is null when the playlist plays. */
internal data class PlaylistOutcome(
    val found: Int = 0,
    val chosen: Boolean = false,
    val fallback: PlaylistFallback? = null,
    val error: Exception? = null,
) {
    /** Without the playlist's name or anything else the library answered. */
    fun describeForLog(): String {
        val line = "playlist browser: found=$found chosen=${if (chosen) "yes" else "no"} " +
            "fallback=${fallback?.word ?: "none"}"
        return if (error == null) line else "$line error=${describeForLog(error)}"
    }
}

/** Finds the playlist called exactly as asked for and plays it, within [TOTAL_MS]. */
internal object PlaylistPlayer {
    const val TOTAL_MS = 15_000L

    /** Connecting and searching together. */
    const val LOOKUP_MS = 10_000L
    const val SEARCH_RETRY_MS = 500L

    /** Swapping the queue takes Plexamp up to about 3 s. */
    const val START_MS = 4_000L

    /** Before this, "is playing" may still be about the previous queue. */
    const val START_SETTLE_MS = 1_000L
    const val START_POLL_MS = 250L

    suspend fun play(name: String, session: PlaylistSession): PlaylistOutcome {
        var outcome = PlaylistOutcome(fallback = PlaylistFallback.CONNECT)
        try {
            val finished = withTimeoutOrNull(TOTAL_MS) {
                var results = emptyList<PlaylistCandidate>()
                withTimeoutOrNull(LOOKUP_MS) {
                    session.connect()
                    outcome = PlaylistOutcome(fallback = PlaylistFallback.NO_RESULTS)
                    while (true) {
                        results = session.search(name)
                        if (results.isNotEmpty()) break
                        delay(SEARCH_RETRY_MS)
                    }
                }
                if (results.isEmpty()) return@withTimeoutOrNull

                outcome = PlaylistOutcome(found = results.size, fallback = PlaylistFallback.NO_MATCH)
                val index = pickPlaylist(results, name) ?: return@withTimeoutOrNull

                outcome = outcome.copy(chosen = true, fallback = PlaylistFallback.NOT_STARTED)
                session.play(index)
                if (started(session)) outcome = outcome.copy(fallback = null)
            }
            if (finished == null) outcome = outcome.copy(fallback = PlaylistFallback.TIMEOUT)
        } catch (e: Exception) {
            rethrowIfCancelled(e)
            outcome = outcome.copy(error = e)
        } finally {
            withContext(NonCancellable) { session.release() }
        }
        return outcome
    }

    /**
     * An error fails at once. Idle or ended only counts once [START_MS] are over, because the player
     * may pass through it while the queue is swapped. Paused is fine: our own speech can hold the
     * audio focus.
     */
    private suspend fun started(session: PlaylistSession): Boolean {
        var waitedMs = 0L
        while (true) {
            val now = session.playback()
            if (now.hasError) return false
            if (now.isPlaying && waitedMs >= START_SETTLE_MS) return true
            if (waitedMs >= START_MS) return now.state != Player.STATE_IDLE && now.state != Player.STATE_ENDED
            delay(START_POLL_MS)
            waitedMs += START_POLL_MS
        }
    }
}

/**
 * [PlaylistSession] on Plexamp's exported Media3 library service. Needs no activity and does not open
 * Plexamp's screen. A MediaBrowser may only be used on its application looper, so those calls (all
 * of them asynchronous) hop to the main thread; the waiting happens wherever the caller runs.
 */
internal class PlexampSession(context: Context) : PlaylistSession {
    private val appContext = context.applicationContext
    private val resultsReady = Channel<Unit>(Channel.CONFLATED)
    private var connecting: ListenableFuture<MediaBrowser>? = null
    private var browser: MediaBrowser? = null
    private var items: List<MediaItem> = emptyList()

    private val listener = object : MediaBrowser.Listener {
        override fun onSearchResultChanged(
            browser: MediaBrowser,
            query: String,
            itemCount: Int,
            params: MediaLibraryService.LibraryParams?,
        ) {
            if (itemCount > 0) resultsReady.trySend(Unit)
        }
    }

    override suspend fun connect() {
        // Asks the package manager; throws when Plexamp or its service does not exist.
        val token = withContext(Dispatchers.IO) {
            SessionToken(appContext, ComponentName(PLEXAMP_PACKAGE, PLEXAMP_LIBRARY_SERVICE))
        }
        withContext(Dispatchers.Main) {
            val future = MediaBrowser.Builder(appContext, token)
                .setApplicationLooper(Looper.getMainLooper())
                .setListener(listener)
                .buildAsync()
            connecting = future
            browser = future.await()
        }
    }

    override suspend fun search(query: String): List<PlaylistCandidate> = withContext(Dispatchers.Main) {
        val browser = connected()
        resultsReady.tryReceive()
        // The reply to search() has no items; the listener says when they can be fetched. Every wait
        // is bounded, because Plexamp may leave a call unanswered while it starts.
        withTimeoutOrNull(REPLY_MS) { browser.search(query, null).await() }
        withTimeoutOrNull(RESULTS_READY_MS) { resultsReady.receive() }
        val found = withTimeoutOrNull(REPLY_MS) {
            browser.getSearchResult(query, 0, PAGE_SIZE, null).await().value
        }
        items = found.orEmpty()
        items.map { item ->
            val data = item.mediaMetadata
            PlaylistCandidate(
                title = data.title?.toString(),
                mediaType = data.mediaType,
                mediaId = item.mediaId,
                browsable = data.isBrowsable,
                playable = data.isPlayable,
            )
        }
    }

    override suspend fun play(index: Int) = withContext(Dispatchers.Main) {
        val browser = connected()
        browser.setMediaItem(items[index])
        browser.prepare()
        browser.play()
    }

    override suspend fun playback(): PlaylistPlayback = withContext(Dispatchers.Main) {
        val browser = connected()
        PlaylistPlayback(browser.playbackState, browser.playerError != null, browser.isPlaying)
    }

    override suspend fun release() = withContext(Dispatchers.Main) {
        // Also covers a connection that is still being made.
        connecting?.let { MediaController.releaseFuture(it) }
        connecting = null
        browser = null
    }

    private fun connected(): MediaBrowser = checkNotNull(browser) { "not connected" }

    private companion object {
        const val PAGE_SIZE = 100
        const val REPLY_MS = 3_000L
        const val RESULTS_READY_MS = 1_500L
    }
}

private val DIRECT = Executor { it.run() }

/** The future's result. Cancelling only stops the waiting; the future itself is left alone. */
private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
    addListener({
        // A cancelled future must not look like the cancellation of this coroutine.
        if (isCancelled) {
            cont.resumeWithException(IllegalStateException("future cancelled"))
        } else {
            try {
                cont.resume(get())
            } catch (e: ExecutionException) {
                cont.resumeWithException(e.cause ?: e)
            }
        }
    }, DIRECT)
}
