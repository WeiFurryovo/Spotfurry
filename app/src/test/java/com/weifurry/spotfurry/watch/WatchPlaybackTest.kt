package com.weifurry.spotfurry.watch

import com.weifurry.spotfurry.data.spotify.CONTROL_PLAYBACK
import com.weifurry.spotfurry.data.spotify.READ_PLAYBACK
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.WEB_STREAMING
import com.weifurry.spotfurry.playback.PlaybackCoordinator
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.WatchTrack
import org.junit.Assert.*
import org.junit.Test

class WatchPlaybackTest {
    private val first = SpotifyLibrarySong("0123456789AaBbCcDdEeFf", "First", "One", true)
    private val second = first.copy(id = first.id.reversed(), name = "Second")
    private val queue = WatchRequest(1, 0, 0, listOf(first, second))
    private val sample = WatchFrame(first.remoteUri!!, "", 100L, 60_000L, false, false,
        previous = false, next = true, seek = true, pause = true, resume = true)
    private val waiting = WatchStatus(queue, WatchStage.BUFFERING)

    @Test fun remoteAndPlaybackGrantsAreDistinct() {
        assertEquals(WatchAccess.LOGIN, watchAccess(false, setOf(WEB_STREAMING, CONTROL_PLAYBACK)))
        assertEquals(WatchAccess.UNKNOWN, watchAccess(true, null))
        assertEquals(WatchAccess.STREAMING, watchAccess(true, setOf(READ_PLAYBACK, CONTROL_PLAYBACK)))
        assertEquals(WatchAccess.CONTROL, watchAccess(true, setOf(WEB_STREAMING)))
        assertEquals(WatchAccess.GRANTED, watchAccess(true, setOf(WEB_STREAMING, CONTROL_PLAYBACK)))
    }

    @Test fun loadingAndCommandAcceptanceCannotClaimPlayback() {
        for (stage in listOf(WatchStage.LOADING, WatchStage.PAGE, WatchStage.TAP, WatchStage.CONNECTING,
            WatchStage.STARTING, WatchStage.FAILED)) {
            val notPlaying = WatchStatus(queue, stage)
            assertNull(notPlaying.advance(sample))
            assertFalse(notPlaying.transport)
            assertFalse(notPlaying.allows(WatchAction.RESUME))
        }
        val initial = waiting.advance(sample)!!
        assertEquals(WatchStage.BUFFERING, initial.stage)
        assertEquals(WatchStage.BUFFERING, initial.advance(sample)!!.stage)
        val moving = initial.advance(sample.copy(position = 1_100))!!
        assertEquals(WatchStage.PLAYING, moving.stage)
        assertTrue(moving.allows(WatchAction.PAUSE))
        assertFalse(moving.allows(WatchAction.RESUME))
        assertEquals(WatchStage.BUFFERING, moving.advance(sample.copy(loading = true))!!.stage)
        val paused = moving.advance(sample.copy(paused = true))!!
        assertTrue(paused.allows(WatchAction.RESUME))
        assertFalse(paused.allows(WatchAction.PAUSE))
        assertEquals(WatchStage.BUFFERING, paused.advance(sample.copy(position = 2_000))!!.stage)
    }

    @Test fun onlyConfirmedLocalQueueItemsCanAdvance() {
        val next = sample.copy(uri = second.remoteUri!!)
        assertNull(waiting.advance(next))
        assertNull(waiting.advance(sample.copy(uri = "spotify:episode:${first.id}", linked = first.remoteUri!!)))
        assertNull(waiting.advance(sample.copy(duration = 0)))
        assertNull(waiting.advance(sample.copy(position = -1)))
        assertNull(waiting.advance(sample.copy(position = 60_001)))
        val started = waiting.advance(sample)!!
        val switched = started.advance(next)!!
        assertEquals(second, switched.song)
        assertEquals(WatchStage.BUFFERING, switched.stage)
        assertNull(switched.advance(next.copy(uri = "spotify:track:aaaaaaaaaaaaaaaaaaaaaa")))
        val relinked = sample.copy(uri = "spotify:track:aaaaaaaaaaaaaaaaaaaaaa", linked = sample.uri)
        assertEquals(first, waiting.advance(relinked)!!.song)
    }

    @Test fun sdkRestrictionsAreRespectedByEveryTransport() {
        val restricted = sample.copy(previous = false, next = false, seek = false, pause = false, resume = false)
        val playing = waiting.advance(restricted)!!.advance(restricted.copy(position = 8_000))!!
        assertTrue(playing.transport)
        assertEquals(listOf(WatchAction.STOP), WatchAction.entries.filter(playing::allows))
        assertFalse(playing.advance(restricted.copy(paused = true))!!.allows(WatchAction.RESUME))
    }

    @Test fun queuePayloadKeepsOrderAndCannotCarryAnotherKindOfUri() {
        val client = SpotifyPlaybackClient()
        val firstUri = requireNotNull(first.remoteUri)
        assertEquals("""{"uris":["${first.remoteUri}","${second.remoteUri}","${first.remoteUri}"]}""",
            client.trackPayload(listOf(firstUri, second.remoteUri!!, firstUri)))
        assertThrows(IllegalArgumentException::class.java) { client.trackPayload(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { client.trackPayload(List(11) { firstUri }) }
        assertThrows(IllegalArgumentException::class.java) { client.trackPayload(listOf("spotify:episode:${first.id}")) }
        assertThrows(IllegalArgumentException::class.java) { WatchRequest(1, 1, 1, listOf(first.copy(playable = false))) }
    }

    @Test fun localStartInvalidatesRemoteWorkAndStopDoesNotReviveIt() {
        val coordinator = PlaybackCoordinator()
        val prior = coordinator.remoteEpoch
        var stopped = false
        val watch = coordinator.Publisher(WatchSource.SPOTIFY, {}, { stopped = true })
        val track = WatchTrack(WatchPhase.WAITING, first.name, first.artists, 0, 0)
        watch.update(track)
        assertNull(coordinator.remoteEpoch)
        coordinator.pause(coordinator.active.value!!.id)
        assertTrue(stopped)
        watch.close()
        assertNotEquals(prior, coordinator.remoteEpoch)
        watch.update(track.copy(phase = WatchPhase.PLAYING))
        assertNull(coordinator.active.value)
    }
}
