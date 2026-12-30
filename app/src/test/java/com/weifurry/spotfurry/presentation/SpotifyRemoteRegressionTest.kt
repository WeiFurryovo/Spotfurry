package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.data.spotify.Denial
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.player.applySpotifyPlaybackFailure
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyRemoteRegressionTest {
    private val state = SpotfurryState.preview().apply {
        syncSpotifyPlayback(Track("remote", "Song", "Artist", 210), 0.5f, true,
            false, RepeatMode.Off, 30, "Device")
    }
    private val commands = RemoteCommandQueue()
    private val gate = CompletableDeferred<Unit>()
    private val generation = state.spotifyGeneration

    @Test fun deniedCommandsKeepPollingAndTheLastConfirmedSnapshot() = runBlocking {
        val messages = mutableListOf<String>()
        val denied = Denial.values().map { IllegalStateException(SpotifyApiException(403, it)) } +
            SpotifySessionException("SCOPE")
        for (failure in denied) {
            commands.submit(state, Tap.Next, { Result.failure(failure) }, { error("unexpected read") }) {
                state.applySpotifyPlaybackFailure(it, "下一首") { hint -> messages.add(hint) }
            }
            assertTrue(state.acceptsSpotifyResult(generation))
            assertFalse(state.isSpotifyNotice)
            assertTrue(state.isPlaying)
            assertEquals("remote", state.currentTrack.id)
            assertFalse(commands.isBusy(generation))
        }
        assertEquals(denied.size, messages.size)
        assertTrue(messages.all { it.startsWith("下一首 · ") })
        assertTrue(messages.any { it.contains("设备") })
        assertTrue(messages.any { it.contains("重新授权") })
        var sent = 0
        commands.submit(state, Tap.Previous, { sent++; Result.success(Unit) }, {}, { throw it })
        assertEquals(1, sent)
    }

    @Test fun readDenialsAndRateLimitsStillSuspendPolling() {
        for (error in listOf(SpotifyApiException(403), SpotifySessionException("SCOPE"),
            SpotifyApiException(429), SpotifySessionException("EXPIRED"))) {
            state.openSpotifyRemote(1L, 0L)
            state.applySpotifyPlaybackFailure(error) { error("not just a toast") }
            assertTrue(state.isSpotifyNotice)
            assertFalse(state.shouldPollSpotify)
        }
    }

    @Test fun trackStartBlocksOtherCommandsAndDropsResultsAfterReselection() = runBlocking {
        var selection = Any()
        val firstSelection = selection
        val read = state.beginSpotifyRead()
        var busy = false
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            commands.startTrack(state, { selection === firstSelection }, {
                gate.await(); Result.success(Unit)
            }, { error("unexpected busy") }, { error("must not navigate") })
        }
        assertTrue(commands.isBusy(generation))
        assertFalse(state.acceptsSpotifyResult(generation, read))
        selection = Any()
        commands.startTrack(state, { true }, { error("second PUT") }, { busy = true }, { error("stale result") })
        assertTrue(busy)
        commands.submit(state, Tap.Next, { error("overlapping skip") }, {}, { throw it })
        gate.complete(Unit)
        first.join()
        assertFalse(commands.isBusy(generation))
    }

    @Test fun closedDetailAndChangedSourceCannotNavigateOrKeepTheQueueBusy() = runBlocking {
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            commands.startTrack(state, { true }, { gate.await(); Result.success(Unit) }, {}, { error("closed") })
        }
        first.cancelAndJoin()
        assertFalse(commands.isBusy(generation))
        commands.startTrack(state, { true }, {
            state.loadPlaylist(state.playlists.first())
            Result.success(Unit)
        }, {}, { error("source changed") })
        assertFalse(commands.isBusy(generation))
        assertFalse(state.isSpotifyPlayback)
    }

    @Test fun trackFailureAllowsManualRetryFromPreviewButDoesNotReplay() = runBlocking {
        val preview = SpotfurryState.preview()
        var attempts = 0
        val outcomes = mutableListOf<Boolean>()
        suspend fun play() = commands.startTrack(preview, { true }, {
            if (++attempts == 1) Result.failure(SpotifyApiException(403)) else Result.success(Unit)
        }, { error("busy") }, { outcomes.add(it.isSuccess) })
        play()
        assertEquals(1, attempts)
        assertFalse(commands.isBusy(preview.spotifyGeneration))
        play()
        assertEquals(listOf(false, true), outcomes)
    }

    @Test fun remoteTracksCannotAcquirePreviewLikes() {
        state.toggleLike()
        assertFalse(state.isLiked)
    }
}
