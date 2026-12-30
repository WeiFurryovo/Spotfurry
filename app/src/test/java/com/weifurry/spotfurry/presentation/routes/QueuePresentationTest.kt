package com.weifurry.spotfurry.presentation.routes

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.playback.WatchQueueItem
import com.weifurry.spotfurry.playback.WatchQueueView
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import org.junit.Assert.*
import org.junit.Test

class QueuePresentationTest {
    private val song = SpotifyLibrarySong("a".repeat(22), "重复曲目", "艺人", true, "cover")

    private fun remote(allowed: Boolean = true, blocked: Set<String> = emptySet()) =
        SpotfurryState.initial().apply {
            openSpotifyRemote(1L, 0L)
            syncSpotifyPlayback(
                track = Track(song.id, song.name, song.artists, 100, song.coverUrl),
                progress = null, isPlaying = false, shuffleEnabled = true, repeatMode = RepeatMode.Queue,
                volumePercent = null, deviceName = null, controlAllowed = allowed, disallowed = blocked
            )
        }

    private fun watchQueue(
        slots: List<Int> = listOf(8, 2),
        canNext: Boolean = true,
        busy: Boolean = false,
        message: String? = null
    ) = WatchQueueView(
        session = 42L, source = "喜欢的歌曲", current = WatchQueueItem(5, song),
        upcoming = slots.map { WatchQueueItem(it, song) },
        shuffle = false, repeat = RepeatMode.Track, canPrevious = true, canNext = canNext,
        busy = busy, message = message
    )

    @Test fun watchQueueOverridesCachedDataAndKeepsRealSlotsForDuplicateSongs() {
        for (state in listOf(remote(allowed = false), SpotfurryState.preview(), SpotfurryState.initial().apply { openSpotifyRemote(1L, 0L) })) {
            val page = state.queuePresentation(listOf(song), "旧提示", "本机曲目", "艺人", "local", watchQueue())
            assertEquals("喜欢的歌曲", page.source)
            assertNull(page.message)
            assertEquals(listOf(true, false, false), page.songs.map { it.current })
            assertEquals(listOf(5, 8, 2), page.songs.map { it.localSlot })
            assertEquals(listOf(null, 8, 2), page.songs.map { it.selectableSlot })
            assertTrue(page.songs.all {
                it.demo == null && it.title == song.name && it.artist == song.artists && it.coverUrl == song.coverUrl
            })
            val controls = requireNotNull(page.controls)
            assertFalse(controls.shuffle)
            assertEquals(RepeatMode.Track, controls.repeat)
            assertTrue(controls.canShuffle && controls.canRepeat && controls.canSkip)
        }
    }

    @Test fun busyWatchQueueRetainsRowsButDisablesSelectionAndSkip() {
        val page = remote().queuePresentation(watchQueue = watchQueue(busy = true))
        assertEquals("正在切换曲目…", page.message)
        assertEquals(listOf(5, 8, 2), page.songs.map { it.localSlot })
        assertTrue(page.songs.all { it.selectableSlot == null })
        assertFalse(requireNotNull(page.controls).canSkip)
    }

    @Test fun watchQueueErrorDoesNotHideOrRenumberUpcomingSongs() {
        val page = remote().queuePresentation(watchQueue = watchQueue(message = "切换失败"))
        assertEquals("切换失败", page.message)
        assertEquals(listOf(null, 8, 2), page.songs.map { it.selectableSlot })
    }

    @Test fun watchQueueUsesCanNextEvenWhenUpcomingIsEmpty() {
        for (canNext in listOf(false, true)) {
            val view = watchQueue(slots = emptyList(), canNext = canNext, message = " ")
            val page = remote().queuePresentation(watchQueue = view)
            assertEquals("暂无后续歌曲", page.message)
            assertTrue(page.songs.single().current)
            assertEquals(canNext, requireNotNull(page.controls).canSkip)
        }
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
            assertNull(row.selectableSlot)
        }
    }

    @Test fun repeatedRemoteSlotsAreReadOnlyAndOnlyTheFirstIsCurrent() {
        val page = remote(allowed = false).queuePresentation(listOf(song, song))
        assertEquals(listOf(true, false, false), page.songs.map { it.current })
        assertTrue(page.songs.all { it.demo == null && it.selectableSlot == null && it.title == song.name })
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
        for (state in listOf(SpotfurryState.initial(), SpotfurryState.initial().apply { openSpotifyRemote(1L, 0L) })) {
            val page = state.queuePresentation(listOf(song), "旧提示")
            assertTrue(page.songs.isEmpty())
            assertNull(page.controls)
            assertNull(page.source)
            assertEquals(state.currentTrack.title, page.message)
        }
    }
}
