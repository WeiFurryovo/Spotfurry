package com.weifurry.spotfurry.presentation.components

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.playplay.PlaylistScanReason
import com.weifurry.spotfurry.playplay.PlaylistScanStats
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HomePlaylistShelfTest {
    private val first = SpotifyLibraryQuery()
    private val next = checkNotNull(first.next())
    private val morning = SpotifyLibraryPlaylist("a".repeat(22), "晨间 Jazz", 5)
    private val evening = SpotifyLibraryPlaylist("b".repeat(22), "Evening JAZZ", null)
    private val empty = SpotifyLibraryPage(emptyList(), 0, null)

    @Test
    fun searchOnlyUsesLoadedPagesAndNeverStartsANewRequest() {
        val shelf = HomePlaylistShelf(1, null, true)
        assertEquals(first, shelf.requested)
        shelf.complete(requireNotNull(shelf.requested), Result.success(SpotifyLibraryPage(listOf(null, morning), 12, next)))
        assertEquals(listOf(morning), shelf.search("  jazz "))
        assertTrue(shelf.search("Evening").isEmpty())
        assertNull(shelf.requested)

        shelf.requestNext()
        assertEquals(next, shelf.requested)
        shelf.complete(requireNotNull(shelf.requested), Result.success(SpotifyLibraryPage(listOf(morning, evening), 12, null)))
        assertEquals(listOf(morning, evening), shelf.search("jAzZ"))
        assertEquals(listOf(morning), shelf.search("晨间"))
        assertEquals(shelf.playlists, shelf.search(""))
        shelf.requestNext()
        assertNull(shelf.requested)
    }

    @Test
    fun missingRowsAreNotAnEmptyAccountAndEmptyStateIdentifiesTheSource() {
        for ((revision, label) in listOf(null to "Web 账号", 2L to "本机账号")) {
            val shelf = HomePlaylistShelf(1, revision, true)
            val binding = if (revision == null) LibraryBinding(LibraryOrigin.WEB, 1L)
                else LibraryBinding(LibraryOrigin.LOCAL, revision)
            shelf.complete(requireNotNull(shelf.requested), Result.success(empty.copy(binding = binding)))
            assertEquals("${label}暂无其他歌单", shelf.emptyLabel)
            for (page in listOf(SpotifyLibraryPage(listOf(null), 1, null),
                SpotifyLibraryPage(emptyList(), 4, null), SpotifyLibraryPage(emptyList(), null, next))) {
                shelf.refresh()
                assertEquals(binding, shelf.requested?.binding)
                shelf.complete(requireNotNull(shelf.requested), Result.success(page.copy(binding = binding)))
                assertEquals("${label}的歌单暂不可用", shelf.emptyLabel)
                assertEquals(page.next?.copy(binding = binding), shelf.next)
            }
        }
    }

    @Test fun emptyLabelsRequireEvidenceAndPageLimitsAreNotAnEnd() {
        val shelf = HomePlaylistShelf(1, 2L, true)
        shelf.complete(requireNotNull(shelf.requested), Result.success(empty))
        assertEquals("尚未确认歌单来源", shelf.emptyLabel)
        shelf.refresh()
        val web = LibraryBinding(LibraryOrigin.WEB, 1L)
        shelf.complete(requireNotNull(shelf.requested), Result.success(empty.copy(binding = web)))
        assertEquals("Web 账号暂无其他歌单", shelf.emptyLabel)
        val local = HomePlaylistShelf(1, 2L, true)
        val bound = LibraryBinding(LibraryOrigin.LOCAL, 2L)
        val stats = PlaylistScanStats(100, 1, 10, null, PlaylistScanReason.PAGE_LIMIT)
        val limited = SpotifyLibraryPage(listOf(morning), null, null, bound, stats)
        local.complete(requireNotNull(local.requested), Result.success(limited))
        assertTrue(local.limited)
        assertTrue(!limited.copy(entries = emptyList()).emptyFirstPage)
        local.refresh()
        local.complete(requireNotNull(local.requested), Result.success(empty.copy(binding = web)))
        assertNotNull(local.error)
        assertEquals(listOf(morning), local.playlists)
        assertEquals(bound, local.binding)
    }

    @Test
    fun failedNextPageKeepsRowsAndRequiresExplicitRetry() {
        val shelf = HomePlaylistShelf(1, null, true)
        val initial = requireNotNull(shelf.requested)
        shelf.complete(initial, Result.success(SpotifyLibraryPage(listOf(morning), 11, next)))
        shelf.requestNext()
        val failed = requireNotNull(shelf.requested)
        shelf.complete(failed, Result.failure(IllegalStateException("private response")))
        assertNotNull(shelf.error)
        assertNull(shelf.requested)
        assertEquals(listOf(morning), shelf.playlists)
        shelf.requestNext()
        val retry = requireNotNull(shelf.requested)
        assertEquals(next, retry)
        assertNotSame(failed, retry)
        assertNull(shelf.error)
        shelf.complete(initial, Result.success(empty))
        shelf.complete(failed, Result.success(empty))
        assertSame(retry, shelf.requested)
        assertEquals(listOf(morning), shelf.playlists)
        shelf.complete(retry, Result.success(SpotifyLibraryPage(listOf(evening), 11, null)))
        assertEquals(listOf(morning, evening), shelf.playlists)
    }

    @Test
    fun emptyDesktopShelfRefreshesOnlyOnDemandAndIgnoresOldResults() {
        val store = HomePlaylistStore()
        val shelf = store.forSource(1, 3, true)
        val initial = requireNotNull(shelf.requested)
        shelf.complete(initial, Result.success(empty))
        shelf.requestNext()
        assertNull(store.forSource(1, 3, true).requested)
        shelf.refresh()
        val refresh = requireNotNull(shelf.requested)
        assertEquals(first, refresh)
        assertNotSame(initial, refresh)
        shelf.refresh()
        shelf.requestNext()
        shelf.complete(initial, Result.failure(IllegalStateException()))
        assertSame(refresh, shelf.requested)
        assertNull(shelf.error)
        shelf.complete(refresh, Result.success(SpotifyLibraryPage(listOf(morning), 1, null)))
        assertEquals(listOf(morning), shelf.playlists)
        assertNull(shelf.requested)
    }

    @Test
    fun refreshRetriesPageOneThenReplacesRowsAndPagination() {
        val shelf = HomePlaylistShelf(1, null, true)
        shelf.complete(requireNotNull(shelf.requested), Result.success(SpotifyLibraryPage(listOf(morning), 21, next)))
        shelf.requestNext()
        val second = requireNotNull(shelf.requested)
        shelf.refresh()
        assertSame(second, shelf.requested)
        shelf.complete(second, Result.success(SpotifyLibraryPage(listOf(evening), 21, next.next())))
        shelf.refresh()
        val failed = requireNotNull(shelf.requested)
        assertEquals(first, failed)
        assertEquals(listOf(morning, evening), shelf.playlists)
        shelf.complete(failed, Result.failure(IllegalStateException()))
        assertNotNull(shelf.error)
        assertNull(shelf.requested)
        assertEquals(next.next(), shelf.next)
        assertEquals(listOf(morning, evening), shelf.playlists)
        shelf.requestNext()
        val retry = requireNotNull(shelf.requested)
        assertEquals(first, retry)
        assertNotSame(failed, retry)
        shelf.complete(failed, Result.success(empty))
        assertSame(retry, shelf.requested)
        val renamed = evening.copy(name = "New name")
        shelf.complete(retry, Result.success(SpotifyLibraryPage(listOf(renamed, renamed), 11, next)))
        assertEquals(listOf(renamed), shelf.playlists)
        assertEquals(next, shelf.next)
        assertNull(shelf.error)
        shelf.refresh()
        shelf.complete(requireNotNull(shelf.requested), Result.success(empty))
        assertTrue(shelf.playlists.isEmpty())
        assertNull(shelf.next)
        assertNull(shelf.requested)
    }

    @Test
    fun returningToThePagerReusesOnlyTheCurrentAccountAndSource() {
        val store = HomePlaylistStore()
        val shelf = store.forSource(1, null, true)
        val initial = requireNotNull(shelf.requested)
        shelf.complete(initial, Result.success(SpotifyLibraryPage(listOf(morning), 1, null)))
        assertSame(shelf, store.forSource(1, null, true))
        assertNull(store.forSource(1, null, true).requested)
        val signedOut = store.forSource(2, null, false)
        assertTrue(signedOut.playlists.isEmpty())
        signedOut.requestNext()
        signedOut.refresh()
        assertNull(signedOut.requested)
        val desktop = store.forSource(2, 3, true)
        desktop.complete(initial, Result.success(SpotifyLibraryPage(listOf(morning), 1, null)))
        assertTrue(desktop.playlists.isEmpty())
        assertEquals(first, desktop.requested)
        assertNotSame(desktop, store.forSource(2, 4, true))
        assertNotSame(shelf, store.forSource(1, null, true))
    }
}
