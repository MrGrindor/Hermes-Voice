package com.hermesvoice

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val TRACK = 1
private const val ALBUM = 10
private const val PLAYLIST = 13

private const val IDLE = 1
private const val BUFFERING = 2
private const val READY = 3
private const val ENDED = 4

private fun item(title: String?, type: Int?) =
    PlaylistCandidate(title, type, mediaId = "id", browsable = type == PLAYLIST, playable = true)

class PickPlaylistTest {
    @Test
    fun playlistWinsOverTracksAndAlbumsWithTheSameTitle() {
        val results = listOf(item("General", TRACK), item("General", ALBUM), item("General", PLAYLIST))
        assertEquals(2, pickPlaylist(results, "General"))
    }

    @Test
    fun caseAndOuterSpacesDoNotMatter() {
        assertEquals(0, pickPlaylist(listOf(item(" Hip hop ", PLAYLIST)), "hip HOP "))
    }

    @Test
    fun aSimilarPlaylistIsNotPicked() {
        val results = listOf(item("General 2", PLAYLIST), item("15. The General Lee", TRACK))
        assertNull(pickPlaylist(results, "General"))
    }

    @Test
    fun missingMetadataNeverMatches() {
        val results = listOf(item(null, PLAYLIST), item("General", null), item("", PLAYLIST))
        assertNull(pickPlaylist(results, "General"))
        assertNull(pickPlaylist(results, " "))
        assertNull(pickPlaylist(emptyList(), "General"))
    }

    @Test
    fun theFirstOfTwoPlaylistsWithTheSameNameIsPicked() {
        val results = listOf(item("General", TRACK), item("General", PLAYLIST), item("General", PLAYLIST))
        assertEquals(1, pickPlaylist(results, "General"))
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistPlayerTest {
    private val general = listOf(item("The General Lee", TRACK), item("General", PLAYLIST))

    private class FakeSession(
        val onConnect: suspend () -> Unit = {},
        val onSearch: suspend (attempt: Int) -> List<PlaylistCandidate>,
        val onPlayback: suspend (poll: Int) -> PlaylistPlayback = { PlaylistPlayback(READY, false, true) },
    ) : PlaylistSession {
        val played = ArrayList<Int>()
        var searches = 0
        var polls = 0
        var releases = 0

        override suspend fun connect() = onConnect()
        override suspend fun search(query: String) = onSearch(++searches)
        override suspend fun play(index: Int) {
            played.add(index)
        }
        override suspend fun playback() = onPlayback(++polls)
        override suspend fun release() {
            // A suspension point, as in the real one: must also work after a cancellation.
            delay(1)
            releases++
        }
    }

    @Test
    fun playsTheExactPlaylistAndReleases() = runTest {
        val session = FakeSession(onSearch = { general })
        val outcome = PlaylistPlayer.play("general", session)
        assertEquals(PlaylistOutcome(found = 2, chosen = true, fallback = null), outcome)
        assertEquals(listOf(1), session.played)
        assertEquals(1, session.releases)
    }

    @Test
    fun searchIsRepeatedUntilThereAreResults() = runTest {
        val session = FakeSession(onSearch = { if (it < 4) emptyList() else general })
        assertNull(PlaylistPlayer.play("General", session).fallback)
        assertEquals(4, session.searches)
    }

    @Test
    fun noResultsGivesUpAfterTheLookupTime() = runTest {
        val session = FakeSession(onSearch = { emptyList() })
        assertEquals(PlaylistFallback.NO_RESULTS, PlaylistPlayer.play("General", session).fallback)
        assertEquals(PlaylistPlayer.LOOKUP_MS + 1, currentTime)
        assertTrue(session.played.isEmpty())
        assertEquals(1, session.releases)
    }

    @Test
    fun noExactPlaylistFallsBackWithoutPlayingOrSearchingAgain() = runTest {
        val session = FakeSession(onSearch = { listOf(item("General", TRACK), item("Generals", PLAYLIST)) })
        val outcome = PlaylistPlayer.play("General", session)
        assertEquals(PlaylistOutcome(found = 2, chosen = false, fallback = PlaylistFallback.NO_MATCH), outcome)
        assertEquals(1, session.searches)
        assertTrue(session.played.isEmpty())
        assertEquals(1, session.releases)
    }

    @Test
    fun aFailedConnectionFallsBackAndReleases() = runTest {
        val session = FakeSession(onConnect = { throw SecurityException("secret") }, onSearch = { general })
        val outcome = PlaylistPlayer.play("General", session)
        assertEquals(PlaylistFallback.CONNECT, outcome.fallback)
        assertEquals(0, session.searches)
        assertEquals(1, session.releases)
    }

    @Test
    fun aHangingConnectionFallsBackAndReleases() = runTest {
        val session = FakeSession(onConnect = { awaitCancellation() }, onSearch = { general })
        assertEquals(PlaylistFallback.CONNECT, PlaylistPlayer.play("General", session).fallback)
        assertEquals(PlaylistPlayer.LOOKUP_MS + 1, currentTime)
        assertEquals(1, session.releases)
    }

    @Test
    fun aPlayerErrorFallsBackAtOnce() = runTest {
        val session = FakeSession(onSearch = { general }, onPlayback = { PlaylistPlayback(IDLE, true, false) })
        val outcome = PlaylistPlayer.play("General", session)
        assertEquals(PlaylistFallback.NOT_STARTED, outcome.fallback)
        assertTrue(outcome.chosen)
        assertEquals(1, session.polls)
        assertEquals(1, session.releases)
    }

    @Test
    fun stayingIdleOrEndedFallsBack() = runTest {
        for (state in listOf(IDLE, ENDED)) {
            val session = FakeSession(onSearch = { general }, onPlayback = { PlaylistPlayback(state, false, false) })
            assertEquals(PlaylistFallback.NOT_STARTED, PlaylistPlayer.play("General", session).fallback)
        }
    }

    @Test
    fun aShortIdleWhileTheQueueIsSwappedIsNotAFailure() = runTest {
        val session = FakeSession(
            onSearch = { general },
            onPlayback = { if (it < 8) PlaylistPlayback(IDLE, false, false) else PlaylistPlayback(READY, false, true) },
        )
        assertNull(PlaylistPlayer.play("General", session).fallback)
    }

    @Test
    fun stillBufferingAtTheEndOfTheWaitCountsAsStarted() = runTest {
        val session = FakeSession(onSearch = { general }, onPlayback = { PlaylistPlayback(BUFFERING, false, false) })
        assertNull(PlaylistPlayer.play("General", session).fallback)
    }

    @Test
    fun theWholeAttemptIsBounded() = runTest {
        val session = FakeSession(onSearch = { general }, onPlayback = { awaitCancellation() })
        assertEquals(PlaylistFallback.TIMEOUT, PlaylistPlayer.play("General", session).fallback)
        assertEquals(PlaylistPlayer.TOTAL_MS + 1, currentTime)
        assertEquals(1, session.releases)
    }

    @Test
    fun cancellingReleasesAndDoesNotFallBack() = runTest {
        val session = FakeSession(onSearch = { awaitCancellation() })
        var returned = false
        val job = launch {
            PlaylistPlayer.play("General", session)
            returned = true
        }
        delay(100)
        job.cancel()
        job.join()
        assertFalse(returned)
        assertEquals(1, session.releases)
    }

    @Test
    fun theLogLineHasNoNamesOrMessages() {
        assertEquals(
            "playlist browser: found=6 chosen=yes fallback=none",
            PlaylistOutcome(found = 6, chosen = true).describeForLog(),
        )
        assertEquals(
            "playlist browser: found=0 chosen=no fallback=connect error=SecurityException",
            PlaylistOutcome(fallback = PlaylistFallback.CONNECT, error = SecurityException("secret")).describeForLog(),
        )
    }
}
