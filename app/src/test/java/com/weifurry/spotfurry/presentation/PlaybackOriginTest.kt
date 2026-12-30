package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackOriginTest {
    private fun remote(playing: Boolean = false) =
        SpotfurryState.preview().apply {
            syncSpotifyPlayback(
                track = Track("remote-1", "Test", "Artist", 180),
                progress = 0.5f,
                isPlaying = playing,
                shuffleEnabled = false,
                repeatMode = RepeatMode.Off,
                volumePercent = 30,
                deviceName = "Watch"
            )
        }

    @Test
    fun openingPausedRemoteItemDoesNotStartPreview() {
        val state = remote()
        state.selectQueueItem(state.currentTrack)
        assertTrue(state.isSpotifyPlayback)
        assertFalse(state.isPlaying)
        assertEquals(0.5f, state.progress, 0.0001f)
    }

    @Test
    fun openingNoticeDoesNotPlayItAsATrack() {
        val state = remote()
        state.showSpotifyPlaybackNotice("没有设备", "请选择播放设备")
        state.selectQueueItem(state.currentTrack)
        assertFalse(state.isPlaying)
        assertTrue(state.isSpotifyPlayback)
        assertEquals(0f, state.progress, 0.0001f)
    }

    @Test
    fun latePreviewTickCannotMoveRemoteClock() {
        val state = remote(playing = true)
        state.advancePreviewBySeconds(1)
        assertEquals(0.5f, state.progress, 0.0001f)
    }

    @Test
    fun pausedPreviewIgnoresLateTick() {
        val state = SpotfurryState.preview()
        state.togglePlayPause()
        val position = state.progress
        state.advancePreviewBySeconds(1)
        assertEquals(position, state.progress, 0.0001f)
    }

    @Test
    fun watchDeviceNameIsNotEvidenceOfLocalPlayback() {
        val state = remote(playing = true)
        assertEquals("遥控 · 播放中", state.playbackLabel)
        assertTrue(state.playbackSummary.contains("Watch"))
        state.showSpotifyPlaybackNotice("登录过期", "请重新授权")
        assertTrue(state.isSpotifyNotice)
        assertFalse(state.playbackSummary.contains("Watch"))
        state.toggleLike()
        assertFalse(state.isLiked)
        state.loadPlaylist(state.playlists.first())
        assertFalse(state.isSpotifyNotice)
        assertEquals("演示播放", state.playbackLabel)
    }

    @Test
    fun staleQueueSelectionAndNonPositiveTicksAreIgnored() {
        val state = SpotfurryState.preview()
        val oldTrack = state.currentTrack
        state.loadPlaylist(state.playlists.last())
        val current = state.currentTrack
        state.selectQueueItem(oldTrack)
        state.advancePreviewBySeconds(-1)
        state.advancePreviewBySeconds(0)
        assertEquals(current.id, state.currentTrackId)
        assertEquals(0f, state.progress, 0.0001f)
    }

    @Test
    fun remoteTransportCannotBeFakedByPreviewCommands() {
        val state = remote()
        state.togglePlayPause()
        state.skipNext()
        state.skipPrevious()
        state.toggleShuffle()
        state.cycleRepeat()
        state.changeVolume(5)
        assertFalse(state.isPlaying)
        assertFalse(state.shuffleEnabled)
        assertEquals(RepeatMode.Off, state.repeatMode)
        assertEquals(30, state.volumePercent)
        assertEquals(0.5f, state.progress, 0.0001f)
    }

    @Test
    fun switchingToDemoAndBackRejectsOldResponses() {
        val state = remote()
        val generation = state.spotifyGeneration
        val oldRead = state.beginSpotifyRead()
        state.loadPlaylist(state.playlists.first())
        assertFalse(state.acceptsSpotifyResult(generation, oldRead))
        state.openSpotifyRemote(1L, 0L)
        assertFalse(state.acceptsSpotifyResult(generation))
        assertTrue(state.acceptsSpotifyResult(state.spotifyGeneration))
        assertTrue(state.isSpotifyNotice)
    }

    @Test
    fun logoutAndNewerReadsInvalidatePendingResults() {
        val state = remote()
        val generation = state.spotifyGeneration
        val first = state.beginSpotifyRead()
        val second = state.beginSpotifyRead()
        assertFalse(state.acceptsSpotifyResult(generation, first))
        assertTrue(state.acceptsSpotifyResult(generation, second))
        state.disconnectSpotify("已清除登录")
        assertFalse(state.shouldPollSpotify)
        assertFalse(state.acceptsSpotifyResult(state.spotifyGeneration))
        assertFalse(state.acceptsSpotifyResult(generation, second))
        assertFalse(state.isPlaying)
        assertTrue(state.isSpotifyNotice)
    }

    @Test
    fun missingRemoteVolumeNeverReusesDemoOrPreviousDeviceValue() {
        val state = remote()
        state.syncSpotifyPlayback(
            track = state.currentTrack,
            progress = 0.5f,
            isPlaying = false,
            shuffleEnabled = false,
            repeatMode = RepeatMode.Off,
            volumePercent = null,
            deviceName = "Other device"
        )
        state.changeVolume(5)
        assertEquals(null, state.volumePercent)
        state.loadPlaylist(state.playlists.first())
        assertEquals(72, state.volumePercent)
    }

    @Test
    fun unknownRemotePositionIsNotDisplayedAsZero() {
        val state = remote()
        state.syncSpotifyPlayback(state.currentTrack, null, true, false, RepeatMode.Off, null, null)
        assertFalse(state.hasProgress)
        assertTrue(state.timeRangeLabel.startsWith("--:--"))
        state.advancePreviewBySeconds(1)
        assertFalse(state.hasProgress)
        state.loadPlaylist(state.playlists.first())
        assertTrue(state.hasProgress)
    }

    @Test
    fun emptyQueueHasNoFakeProgress() {
        val state = SpotfurryState(emptyList(), emptyList(), "empty")
        assertFalse(state.isPlaying)
        assertEquals(0f, state.progress, 0.0001f)
        assertEquals("暂无播放", state.playbackLabel)
        assertFalse(state.shouldPollSpotify)
    }

    @Test
    fun explicitPlaylistChoiceStillAllowsPreviewControls() {
        val state = remote()
        state.loadPlaylist(state.playlists.first())
        state.selectQueueItem(state.queue.last())
        state.advancePreviewBySeconds(1)
        assertEquals(state.queue.last().id, state.currentTrackId)
        assertTrue(state.isPlaying)
        assertFalse(state.isSpotifyPlayback)
        assertTrue(state.progress > 0f)
    }
}
