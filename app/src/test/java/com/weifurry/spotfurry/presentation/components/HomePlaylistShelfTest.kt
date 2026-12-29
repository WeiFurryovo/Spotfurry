package com.weifurry.spotfurry.presentation.components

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

    @Test
    fun searchOnlyUsesLoadedPagesAndNeverStartsANewRequest() {
        val shelf = HomePlaylistShelf(1, null, true)
        assertEquals(first, shelf.requested)
        shelf.complete(first, Result.success(SpotifyLibraryPage(listOf(null, morning), 12, next)))
        assertEquals(listOf(morning), shelf.search("  jazz "))
        assertTrue(shelf.search("Evening").isEmpty())
        assertNull(shelf.requested)

        shelf.requestNext()
        assertEquals(next, shelf.requested)
        shelf.complete(next, Result.success(SpotifyLibraryPage(listOf(morning, evening), 12, null)))
        assertEquals(listOf(morning, evening), shelf.search("jAzZ"))
        assertEquals(listOf(morning), shelf.search("晨间"))
        assertEquals(shelf.playlists, shelf.search(""))
        shelf.requestNext()
        assertNull(shelf.requested)
    }

    @Test
    fun failedNextPageKeepsRowsAndRequiresExplicitRetry() {
        val shelf = HomePlaylistShelf(1, null, true)
        shelf.complete(first, Result.success(SpotifyLibraryPage(listOf(morning), 11, next)))
        shelf.requestNext()
        shelf.complete(next, Result.failure(IllegalStateException("private response")))
        assertNotNull(shelf.error)
        assertNull(shelf.requested)
        assertEquals(listOf(morning), shelf.playlists)
        shelf.requestNext()
        assertEquals(next, shelf.requested)
        assertNull(shelf.error)
        shelf.complete(first, Result.success(SpotifyLibraryPage(emptyList(), 0, null)))
        assertEquals(next, shelf.requested)
        assertEquals(listOf(morning), shelf.playlists)
    }

    @Test
    fun returningToThePagerReusesOnlyTheCurrentAccountAndSource() {
        val store = HomePlaylistStore()
        val shelf = store.forSource(1, null, true)
        shelf.complete(first, Result.success(SpotifyLibraryPage(listOf(morning), 1, null)))
        assertSame(shelf, store.forSource(1, null, true))
        assertNull(store.forSource(1, null, true).requested)
        val signedOut = store.forSource(2, null, false)
        assertTrue(signedOut.playlists.isEmpty())
        signedOut.requestNext()
        assertNull(signedOut.requested)
        val desktop = store.forSource(2, 3, true)
        assertEquals(first, desktop.requested)
        assertNotSame(desktop, store.forSource(2, 4, true))
        assertNotSame(shelf, store.forSource(1, null, true))
    }
}
