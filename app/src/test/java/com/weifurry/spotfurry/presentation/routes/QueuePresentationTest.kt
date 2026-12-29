package com.weifurry.spotfurry.presentation.routes

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import org.junit.Assert.*
import org.junit.Test

class QueuePresentationTest {
    private val song = SpotifyLibrarySong("a".repeat(22), "重复曲目", "艺人", true, "cover")

    private fun remote(allowed: Boolean = true, blocked: Set<String> = emptySet()) =
        SpotfurryState.initial(true).apply {
            syncSpotifyPlayback(
                track = Track(song.id, song.name, song.artists, 100, song.coverUrl),
                progress = null, isPlaying = false, shuffleEnabled = true, repeatMode = RepeatMode.Queue,
                volumePercent = null, deviceName = null, controlAllowed = allowed, disallowed = blocked
            )
        }

    @Test fun localSessionReplacesEveryOtherSourceAndControl() {
        for (state in listOf(remote(), SpotfurryState.preview())) {
            val page = state.queuePresentation(listOf(song), "旧提示", "本机曲目", "本机艺人", "local")
            assertNull(page.controls)
            assertNull(page.message)
            val row = page.songs.single()
            assertEquals("本机曲目", row.title)
            assertEquals("本机艺人", row.artist)
            assertEquals("local", row.coverUrl)
            assertTrue(row.current)
            assertNull(row.demo)
        }
    }

    @Test fun repeatedRemoteSlotsAreReadOnlyAndOnlyTheFirstIsCurrent() {
        val page = remote(allowed = false).queuePresentation(listOf(song, song))
        assertEquals(listOf(true, false, false), page.songs.map { it.current })
        assertTrue(page.songs.all { it.demo == null && it.title == song.name })
        assertNull(page.message)
        val controls = requireNotNull(page.controls)
        assertTrue(controls.shuffle)
        assertEquals(RepeatMode.Queue, controls.repeat)
        assertFalse(controls.canShuffle || controls.canRepeat || controls.canSkip)
    }

    @Test fun restrictionsApplySeparatelyAndRespectTheNextRepeatMode() {
        val state = remote(blocked = setOf("skipping_next", "toggling_repeat_track"))
        val controls = requireNotNull(state.queuePresentation().controls)
        assertFalse(controls.canSkip)
        assertFalse(controls.canRepeat)
        assertTrue(controls.canShuffle)
    }

    @Test fun queueStatusNeverReplacesTheCurrentRemoteTrack() {
        val state = remote()
        val loading = state.queuePresentation()
        val empty = state.queuePresentation(emptyList())
        val failed = state.queuePresentation(listOf(song), "队列加载失败")
        assertEquals("正在加载队列…", loading.message)
        assertEquals("暂无后续歌曲", empty.message)
        assertEquals("队列加载失败", failed.message)
        for (page in listOf(loading, empty, failed)) {
            assertTrue(page.songs.single().current)
            assertTrue(requireNotNull(page.controls).canSkip)
        }
    }

    @Test fun demoOnlyOffersItsOwnTracksAndFollowsSelection() {
        val state = SpotfurryState.preview()
        state.selectQueueItem(state.queue.last())
        val page = state.queuePresentation(listOf(song), "旧提示")
        assertNull(page.message)
        assertEquals(state.queue, page.songs.map { it.demo })
        assertSame(state.currentTrack, page.songs.single { it.current }.demo)
    }

    @Test fun emptyAndNoticeStatesNeverExposeSongsOrControls() {
        for (state in listOf(SpotfurryState.initial(false), SpotfurryState.initial(true))) {
            val page = state.queuePresentation(listOf(song), "旧提示")
            assertTrue(page.songs.isEmpty())
            assertNull(page.controls)
            assertNull(page.source)
            assertEquals(state.currentTrack.title, page.message)
        }
    }
}
