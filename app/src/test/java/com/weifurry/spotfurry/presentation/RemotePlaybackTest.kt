package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.data.spotify.CONTROL_PLAYBACK
import com.weifurry.spotfurry.data.spotify.READ_PLAYBACK
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackSnapshot
import com.weifurry.spotfurry.data.spotify.SpotifyRepeatMode
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionState
import com.weifurry.spotfurry.data.spotify.SpotifySessionStore
import com.weifurry.spotfurry.data.spotify.SpotifyTokens
import com.weifurry.spotfurry.playback.RemoteDevice
import com.weifurry.spotfurry.presentation.navigation.*
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.player.refreshRemotePlayback
import com.weifurry.spotfurry.presentation.player.remoteTransportVisible
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class RemotePlaybackTest {
    private val player = SpotfurryState.initial()
    private var epoch: Long? = 4L
    private var visible = true
    private var reads = 0
    private var loads = 0
    private var scopes = setOf(READ_PLAYBACK, CONTROL_PLAYBACK)
    private val web = SpotifySession(object : SpotifySessionStore {
        override val state = SpotifySessionState()
        override fun load(): SpotifyTokens {
            loads++
            return SpotifyTokens("test", Long.MAX_VALUE, scopes = scopes)
        }
        override fun clear() = Unit
        override fun save(tokens: SpotifyTokens) = Unit
    }, dispatcher = Dispatchers.Unconfined)
    private val device = RemoteDevice("one", "Living room")
    private val snapshot = SpotifyPlaybackSnapshot(
        id = "track", title = "Title", artist = "Artist", durationSeconds = 180,
        progress = .5f, positionMs = 90_000, restricted = false, isPlaying = true,
        shuffleEnabled = true, repeatMode = SpotifyRepeatMode.Context,
        volumePercent = 55, deviceName = device.name, target = device
    )
    private var reply: suspend () -> Result<SpotifyPlaybackSnapshot?> = { Result.success(snapshot) }
    private fun enter() = player.openSpotifyRemote(web.accountGeneration(), requireNotNull(epoch))
    private suspend fun refresh() = player.refreshRemotePlayback(
        player.spotifyGeneration, web, { epoch }, { visible }, { reads++; reply() }, { error(it) }
    )

    @Test fun onlyPlayerAndQueueArePollingSurfaces() {
        assertTrue(remoteTransportVisible(NowPlayingScreen, 0))
        assertTrue(remoteTransportVisible(NowPlayingScreen, 1))
        assertTrue(remoteTransportVisible(QueueScreen, 2))
        assertFalse(remoteTransportVisible(NowPlayingScreen, 2))
        for (screen in listOf(null, LibraryScreen, SpotifyLibraryScreen, SettingsScreen, SpotifyAccountScreen)) {
            assertFalse(remoteTransportVisible(screen, 0))
            assertFalse(remoteTransportVisible(screen, 1))
        }
    }

    @Test fun webLoginAndLeavingDemoNeverOptIntoPlaybackReads() = runBlocking {
        assertFalse(refresh())
        assertEquals(0, loads)
        assertTrue(web.hasSession())
        assertFalse(refresh())
        player.loadPlaylist(player.playlists.first())
        player.returnToIdle()
        assertFalse(refresh())
        assertEquals(0, reads)
        enter()
        visible = false
        assertFalse(refresh())
        assertEquals(0, reads)
        visible = true
        assertTrue(refresh())
        assertEquals(1, reads)
        assertSame(device, player.remoteTarget)
        assertEquals(.5f, player.progress, 0f)
        assertEquals(55, player.volumePercent)
        player.returnToIdle()
        assertTrue(player.queue.isEmpty())
        assertNull(player.remoteTarget)
        assertNull(player.remoteDeviceName)
        assertNull(player.volumePercent)
        assertFalse(player.isPlaying || player.hasProgress || player.shuffleEnabled || player.controlAllowed)
        assertFalse(refresh())
        assertEquals(1, reads)
        assertTrue(web.hasSession())
    }

    @Test fun readOnlyAndInactiveResponsesNeverCreateAControlTarget() = runBlocking {
        scopes = setOf(READ_PLAYBACK)
        enter()
        assertTrue(refresh())
        assertTrue(player.remoteSnapshotFor(web.accountGeneration()))
        assertFalse(player.controlAllowed)
        assertNull(player.remoteTarget)
        assertNull(player.volumePercent)
        reply = { Result.success(null) }
        assertFalse(refresh())
        assertTrue(player.isSpotifyNotice && player.shouldPollSpotify)
        assertFalse(player.remoteSnapshotFor(web.accountGeneration()))
        assertNull(player.remoteDeviceName)
        assertFalse(player.hasProgress || player.isPlaying)
    }

    @Test fun readDenialIsScopedToRemoteAndDoesNotRetryOrLogOut() = runBlocking {
        reply = { Result.failure(SpotifyApiException(403)) }
        enter()
        assertFalse(refresh())
        assertTrue(player.isSpotifyNotice)
        assertTrue(player.currentTrack.title.contains("遥控"))
        assertFalse(refresh())
        assertEquals(1, reads)
        assertTrue(web.hasSession())
        epoch = null
        player.reconcileRemote(web.accountGeneration(), epoch)
        assertTrue(player.queue.isEmpty())
        epoch = 5L
        assertFalse(refresh())
        assertEquals(1, reads)
    }

    @Test fun selectingWatchDuringAReadDropsTheRemoteResultAndNeverReopensIt() = runBlocking {
        enter()
        val gate = CompletableDeferred<Unit>()
        reply = { gate.await(); Result.failure(SpotifyApiException(403)) }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { refresh() }
        assertEquals(1, reads)
        epoch = null
        player.reconcileRemote(web.accountGeneration(), epoch)
        assertFalse(player.isSpotifyPlayback)
        epoch = 5L
        gate.complete(Unit)
        assertFalse(pending.await())
        assertFalse(refresh())
        assertEquals(1, reads)
        assertTrue(player.queue.isEmpty())
        assertTrue(web.hasSession())
    }

    @Test fun watchStartAndStopBetweenFramesDoesNotRestoreAStaleRemote() = runBlocking {
        enter()
        assertTrue(refresh())
        epoch = 5L
        assertFalse(refresh())
        player.reconcileRemote(web.accountGeneration(), epoch)
        assertFalse(player.isSpotifyPlayback)
        assertNull(player.remoteTarget)
        assertEquals(1, reads)
    }

    @Test fun changedAccountInvalidatesEvenAnUnansweredFirstRead() = runBlocking {
        enter()
        web.clear()
        assertFalse(refresh())
        player.reconcileRemote(web.accountGeneration(), epoch)
        assertTrue(player.queue.isEmpty())
        assertFalse(player.shouldPollSpotify)
        assertEquals(0, reads)
    }

    @Test fun lateErrorsAndSuccessCannotOverrideWatchExitOrNewerSelection() = runBlocking {
        for (change in listOf<() -> Unit>({ player.returnToIdle() }, { enter() }, { visible = false }, { epoch = null })) {
            for (response in listOf(Result.success(snapshot), Result.failure(SpotifyApiException(403)))) {
                visible = true
                epoch = 4L
                enter()
                val gate = CompletableDeferred<Unit>()
                reply = { gate.await(); response }
                val pending = async(start = CoroutineStart.UNDISPATCHED) { refresh() }
                assertFalse(pending.isCompleted)
                change()
                val before = player.currentTrack
                gate.complete(Unit)
                assertFalse(pending.await())
                assertEquals(before, player.currentTrack)
                assertFalse(player.isPlaying)
                assertNull(player.remoteTarget)
            }
        }
    }

    @Test fun exitingRemoteInvalidatesQueuedControlsWithoutPausingOrReplaying() = runBlocking {
        enter()
        assertTrue(refresh())
        val commands = RemoteCommandQueue { epoch }
        val gate = CompletableDeferred<Unit>()
        var sends = 0
        suspend fun next() = commands.submit(player, RemoteCommandQueue.Tap.Next, {
            sends++
            gate.await()
            Result.success(Unit)
        }, { error("refresh after exit") }, { throw it })
        val pending = async(start = CoroutineStart.UNDISPATCHED) { next() }
        next()
        assertTrue(commands.isBusy(player.spotifyGeneration))
        assertFalse(commands.isStartingTrack(player.spotifyGeneration))
        player.returnToIdle()
        assertFalse(commands.isBusy(player.spotifyGeneration))
        gate.complete(Unit)
        pending.await()
        assertEquals(1, sends)
        assertEquals(1, reads)
        assertFalse(player.shouldPollSpotify)
    }
}
