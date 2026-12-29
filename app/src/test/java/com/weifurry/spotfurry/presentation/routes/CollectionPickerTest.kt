package com.weifurry.spotfurry.presentation.routes

import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.TrackSearchPage
import com.weifurry.spotfurry.playback.WatchQueuePage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CollectionPickerTest {
    private val id = "0123456789AaBbCcDdEeFf"
    private val song = SpotifyLibrarySong(id, "Song", "Artist", true)
    private val query = SpotifyLibraryQuery(SpotifyLibraryPlaylist(id, "List", 14), 10)
    private val page = WatchQueuePage.library(query,
        SpotifyLibraryPage(listOf(null, song, song.copy(playable = false), song), 14, null))

    @Test fun duplicateRowsNeedBothTheReportedUrlAndTheOriginalSlot() {
        val playing = page.sourceKey to 13
        assertFalse(page.matchesPlayback(song, 1, song.webUrl, playing))
        assertTrue(page.matchesPlayback(song, 3, song.webUrl, playing))
        assertFalse(page.matchesPlayback(song, 3, null, playing))
        assertFalse(page.matchesPlayback(song, 3, song.copy(id = id.reversed()).webUrl, playing))
        assertTrue(page.matchesPlayback(song, 1, song.webUrl, null))
    }

    @Test fun searchUsesItsOwnOffsetAndFallsBackToUrlForAnotherSource() {
        val results = TrackSearchPage(listOf(song, song), null)
        val search = WatchQueuePage.search("Song", true, 10, results)
        val playing = search.sourceKey to 11
        assertFalse(search.matchesPlayback(song, 0, song.webUrl, playing))
        assertTrue(search.matchesPlayback(song, 1, song.webUrl, playing))
        assertTrue(page.matchesPlayback(song, 3, song.webUrl, playing))
    }

    @Test fun unusablePageCanResolveAnotherPageAndRapidTapsDoNotReplaceTheRequest() = runBlocking {
        val first = WatchQueuePage.library(query.copy(offset = 0),
            SpotifyLibraryPage(List(10) { null }, 14, query))
        val seed = requireNotNull(page.select(1))
        val picker = CollectionPicker()
        picker.start(false)
        val request = requireNotNull(picker.pending)
        picker.start(true)
        assertSame(request, picker.pending)
        val chosen = picker.load(request, first, { true }) { visible, shuffle, current ->
            assertSame(first, visible)
            assertFalse(shuffle)
            assertTrue(current())
            seed
        }
        assertSame(seed, chosen)
        assertNull(picker.pending)
        assertNull(picker.failure)
    }

    @Test fun emptyAndFailedLookupsRequireANewExplicitTap() = runBlocking {
        val picker = CollectionPicker()
        picker.start(true)
        val first = requireNotNull(picker.pending)
        assertNull(picker.load(first, page, { true }) { _, shuffle, _ -> assertTrue(shuffle); null })
        assertTrue(requireNotNull(picker.failure).shuffle)
        assertNull(picker.pending)
        assertNull(picker.load(first, page, { true }) { _, _, _ -> error("stale lookup") })
        picker.start(true)
        assertNull(picker.failure)
        assertNull(picker.load(requireNotNull(picker.pending), page, { true }) { _, _, _ -> error("offline") })
        assertNotNull(picker.failure)
        assertNull(picker.pending)
        picker.start(false)
        assertNotNull(picker.load(requireNotNull(picker.pending), page, { true }) { _, _, _ -> page.select(1) })
        assertNull(picker.failure)
    }

    @Test fun dismissAndReselectEvenInTheSameModeFencesTheOldResult() = runBlocking {
        val picker = CollectionPicker()
        picker.start(false)
        val old = requireNotNull(picker.pending)
        val result = picker.load(old, page, { true }) { _, _, current ->
            picker.cancel()
            picker.start(false)
            assertFalse(current())
            page.select(3)
        }
        assertNull(result)
        assertNotNull(picker.pending)
        assertNull(picker.failure)
    }

    @Test fun leavingTheWindowDropsBothTheResultAndAnError() = runBlocking {
        for (fail in listOf(false, true)) {
            val picker = CollectionPicker()
            picker.start(false)
            var visible = true
            val result = picker.load(requireNotNull(picker.pending), page, { visible }) { _, _, current ->
                visible = false
                assertFalse(current())
                if (fail) error("late error") else page.select(1)
            }
            assertNull(result)
            assertNull(picker.pending)
            assertNull(picker.failure)
        }
    }
}
