package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.data.spotify.PlaybackCooldown
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.presentation.model.Playlist
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.navigation.QueueScreen
import com.weifurry.spotfurry.presentation.navigation.LibraryScreen
import com.weifurry.spotfurry.presentation.navigation.NowPlayingScreen
import com.weifurry.spotfurry.presentation.navigation.SpotfurryScreen
import com.weifurry.spotfurry.presentation.navigation.SpotifyLibraryScreen
import com.weifurry.spotfurry.presentation.navigation.backFrom
import com.weifurry.spotfurry.presentation.navigation.openOnce
import com.weifurry.spotfurry.presentation.player.RemoteCommand
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class WearStabilityTest {
    private fun remote() = SpotfurryState.preview().apply {
        syncSpotifyPlayback(Track("remote", "Song", "Artist", 180), 0.5f, true,
            false, RepeatMode.Off, 30, "Device")
    }

    @Test fun browsingAndQueueShareTheSinglePlayerRoot() {
        val stack = mutableListOf<SpotfurryScreen>(NowPlayingScreen)
        repeat(3) {
            stack.openOnce(LibraryScreen)
            stack.openOnce(SpotifyLibraryScreen)
            stack.backFrom(SpotifyLibraryScreen)
            assertEquals(LibraryScreen, stack.last())
            stack.openOnce(NowPlayingScreen)
            stack.openOnce(QueueScreen)
            stack.backFrom(QueueScreen)
            assertEquals(listOf(NowPlayingScreen), stack)
        }
    }

    @Test fun onlyCurrentAccountSnapshotsCanSupplyActions() {
        val state = remote()
        assertFalse(state.remoteSnapshotFor(0L))
        state.syncSpotifyPlayback(Track("remote", "Song", "Artist", 180), 0.5f, true,
            false, RepeatMode.Off, 30, "Device", account = 1L)
        assertTrue(state.remoteSnapshotFor(1L))
        assertFalse(state.remoteSnapshotFor(2L))
        state.openSpotifyRemote()
        assertFalse(state.remoteSnapshotFor(1L))
        state.loadPlaylist(state.playlists.first())
        assertFalse(state.remoteSnapshotFor(1L))
    }

    @Test fun returningToExistingDestinationDoesNotGrowStack() {
        val stack = mutableListOf("home")
        stack.openOnce("now")
        repeat(20) {
            stack.openOnce("queue")
            stack.openOnce("now")
            stack.openOnce("library")
            stack.openOnce("apple")
            stack.backFrom("apple")
            stack.backFrom("apple")
            assertEquals("library", stack.last())
            stack.openOnce("now")
        }
        assertEquals(listOf("home", "now"), stack)
        stack.openOnce("home")
        stack.backFrom("home")
        assertEquals(listOf("home"), stack)
    }

    @Test fun previewEndsAtExactlyOneHundredTicks() {
        val q = listOf(Track("a", "A", "Artist", 100), Track("b", "B", "Artist", 101))
        val state = SpotfurryState(emptyList(), q, "a")
        state.loadPlaylist(Playlist("tracks", "Test", "Demo", q))
        repeat(99) { state.advancePreviewBySeconds(1) }
        assertEquals("1:39 / 1:40", state.timeRangeLabel)
        state.advancePreviewBySeconds(1)
        assertEquals("b", state.currentTrackId)
        assertEquals("0:00 / 1:41", state.timeRangeLabel)
    }

    @Test fun remotePositionIsNotRoundedViaTruncatedTotalDuration() {
        val playback = requireNotNull(SpotifyPlaybackClient().decodePlayback(
            """{"item":{"name":"Track","duration_ms":180999},"progress_ms":90000}"""
        ))
        val state = remote()
        state.syncSpotifyPlayback(state.currentTrack, playback.progress, true,
            false, RepeatMode.Queue, null, null, playback.positionMs)
        assertEquals("1:30 / 3:00", state.timeRangeLabel)
    }

    @Test fun selectedDemoSurvivesRecreationEvenWithAValidAccount() {
        val state = remote()
        state.loadPlaylist(state.playlists.last())
        state.selectQueueItem(state.queue.last())
        state.toggleShuffle()
        state.toggleLike()
        state.advancePreviewBySeconds(75)
        state.togglePlayPause()
        val restored = SpotfurryState.restoreSelection(state.saveSelection(), authenticated = true)
        assertFalse(restored.isSpotifyPlayback)
        assertFalse(restored.isPlaying)
        assertTrue(restored.isLiked)
        assertTrue(restored.shuffleEnabled)
        assertEquals(state.currentTrack, restored.currentTrack)
        assertEquals(state.timeRangeLabel, restored.timeRangeLabel)
        assertEquals(state.nextTrackLabel, restored.nextTrackLabel)
    }

    @Test fun remoteRecreationAlwaysUsesAFreshSnapshot() {
        val saved = remote().saveSelection()
        assertEquals("remote", saved)
        assertTrue(SpotfurryState.restoreSelection(saved, true).shouldPollSpotify)
        val expired = SpotfurryState.restoreSelection(saved, false)
        assertTrue(expired.isSpotifyNotice)
        assertFalse(expired.shouldPollSpotify)
        assertFalse(expired.isPlaying)
        assertFalse(SpotfurryState.restoreSelection("bad json", true).isSpotifyPlayback)
    }

    @Test fun cooldownIsMonotonicAndExpires() {
        var clock = 1200L
        val limiter = PlaybackCooldown { clock }
        limiter.checkAllowed()
        limiter.onRateLimited("6")
        clock += 2000
        limiter.onRateLimited("1")
        clock += 3999
        assertEquals(429, assertThrows(SpotifyApiException::class.java) { limiter.checkAllowed() }.statusCode)
        clock++
        limiter.checkAllowed()
        limiter.onRateLimited("bad")
        assertThrows(SpotifyApiException::class.java) { limiter.checkAllowed() }
        clock += 30_000
        limiter.checkAllowed()
    }

    @Test fun rapidVolumePressesAccumulateAndOnlyLastTargetIsFlushed() = runBlocking {
        val state = remote()
        val queue = RemoteCommandQueue()
        val sent = mutableListOf<RemoteCommand>()
        val gate = CompletableDeferred<Unit>()
        var refreshes = 0
        val oldRead = state.beginSpotifyRead()
        suspend fun tap() = queue.submit(state, Tap.Volume(5), {
            sent.add(it)
            gate.await()
            Result.success(Unit)
        }, { refreshes++ }, { throw it })
        val first = launch(start = CoroutineStart.UNDISPATCHED) { tap() }
        tap()
        tap()
        assertTrue(queue.isBusy(state.spotifyGeneration))
        assertFalse(state.acceptsSpotifyResult(state.spotifyGeneration, oldRead))
        assertEquals(listOf(RemoteCommand.Volume(35)), sent)
        gate.complete(Unit)
        first.join()
        assertEquals(listOf(RemoteCommand.Volume(35), RemoteCommand.Volume(45)), sent)
        assertEquals(1, refreshes)
        assertEquals(30, state.volumePercent)
        assertFalse(queue.isBusy(state.spotifyGeneration))
    }

    @Test fun repeatedTogglesAndSkipsUseOrderedIntent() = runBlocking {
        val state = remote()
        val queue = RemoteCommandQueue()
        val sent = mutableListOf<RemoteCommand>()
        val gate = CompletableDeferred<Unit>()
        suspend fun tap(action: Tap) = queue.submit(state, action, {
            sent.add(it)
            gate.await()
            Result.success(Unit)
        }, {}, { throw it })
        val first = launch(start = CoroutineStart.UNDISPATCHED) { tap(Tap.PlayPause) }
        tap(Tap.PlayPause)
        repeat(2) { tap(Tap.Shuffle) }
        repeat(2) { tap(Tap.Repeat) }
        repeat(2) { tap(Tap.Next) }
        gate.complete(Unit)
        first.join()
        assertEquals(listOf(
            RemoteCommand.Play(false), RemoteCommand.Play(true),
            RemoteCommand.Shuffle(true), RemoteCommand.Shuffle(false),
            RemoteCommand.Repeat(RepeatMode.Queue), RemoteCommand.Repeat(RepeatMode.Track),
            RemoteCommand.Next, RemoteCommand.Next
        ), sent)
    }

    @Test fun oldCommandFailureCannotOverwriteAnotherSource() = runBlocking {
        val state = remote()
        val queue = RemoteCommandQueue()
        val gate = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.submit(state, Tap.Next, {
                gate.await()
                Result.failure(SpotifyApiException(404))
            }, { error("stale refresh") }, { error("stale error") })
        }
        state.loadPlaylist(state.playlists.first())
        gate.complete(Unit)
        first.join()
        assertFalse(state.isSpotifyPlayback)
    }

    @Test fun manualSkipIsNotBlockedByAutomaticTrackRepeat() {
        val state = SpotfurryState.preview()
        val first = state.currentTrackId
        state.cycleRepeat()
        assertEquals(RepeatMode.Track, state.repeatMode)
        state.advancePreviewBySeconds(state.currentTrack.durationSeconds)
        assertEquals(first, state.currentTrackId)
        state.skipNext()
        assertEquals(state.queue[1].id, state.currentTrackId)
        state.skipPrevious()
        assertEquals(first, state.currentTrackId)
    }

    @Test fun rateLimitSuspendsPollingWithoutLoggingOut() {
        val state = remote()
        val old = state.spotifyGeneration
        state.suspendSpotify("请求过多", "稍后再试")
        assertFalse(state.shouldPollSpotify)
        assertFalse(state.acceptsSpotifyResult(old))
        val restored = SpotfurryState.restoreSelection(state.saveSelection(), true)
        assertTrue(restored.isSpotifyNotice)
        assertFalse(restored.shouldPollSpotify)
        restored.openSpotifyRemote()
        assertTrue(restored.shouldPollSpotify)
    }

    @Test fun failedCommandDoesNotReplayPendingSkips() = runBlocking {
        val state = remote()
        val queue = RemoteCommandQueue()
        val gate = CompletableDeferred<Unit>()
        var sends = 0
        var failures = 0
        suspend fun tap() = queue.submit(state, Tap.Next, {
            sends++
            gate.await()
            Result.failure(SpotifyApiException(404))
        }, { error("unexpected refresh") }, { failures++ })
        val first = launch(start = CoroutineStart.UNDISPATCHED) { tap() }
        tap()
        gate.complete(Unit)
        first.join()
        assertEquals(1, sends)
        assertEquals(1, failures)
        assertFalse(queue.isBusy(state.spotifyGeneration))
    }

    @Test fun pendingCommandsNeverRunAfterCancellation() = runBlocking {
        val state = remote()
        val queue = RemoteCommandQueue()
        val gate = CompletableDeferred<Unit>()
        val first = launch(start = CoroutineStart.UNDISPATCHED) {
            queue.submit(state, Tap.PlayPause, { gate.await(); Result.success(Unit) }, {}, { throw it })
        }
        first.cancelAndJoin()
        assertFalse(queue.isBusy(state.spotifyGeneration))
    }

    @Test fun briefLocalSessionInvalidatesQueuedRemoteActions() = runBlocking {
        val state = remote()
        val hub = com.weifurry.spotfurry.playback.PlaybackCoordinator()
        val local = hub.Publisher(com.weifurry.spotfurry.playback.WatchSource.SAMPLE, {}, {})
        val queue = RemoteCommandQueue { hub.remoteEpoch }
        val gate = CompletableDeferred<Unit>()
        var sent = 0
        suspend fun tap() = queue.submit(state, Tap.Next, {
            sent++
            gate.await()
            Result.success(Unit)
        }, { error("stale refresh") }, { error("stale error") })
        val first = launch(start = CoroutineStart.UNDISPATCHED) { tap() }
        tap()
        local.update(com.weifurry.spotfurry.playback.WatchTrack(
            com.weifurry.spotfurry.playback.WatchPhase.PLAYING, "trial", "", 0, 24000
        ))
        tap()
        local.close()
        gate.complete(Unit)
        first.join()
        assertEquals(1, sent)
        assertFalse(queue.isBusy(state.spotifyGeneration))
    }
}
