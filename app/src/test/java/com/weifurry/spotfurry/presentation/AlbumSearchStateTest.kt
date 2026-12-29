package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.data.spotify.AlbumSearchPage
import com.weifurry.spotfurry.data.spotify.Denial
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.Playlists
import com.weifurry.spotfurry.data.spotify.TrackSearchPage
import com.weifurry.spotfurry.presentation.components.AlbumAccess
import com.weifurry.spotfurry.presentation.components.SavedAlbumPreview
import com.weifurry.spotfurry.presentation.routes.LibraryBackTarget
import com.weifurry.spotfurry.presentation.routes.MusicSearchState
import com.weifurry.spotfurry.presentation.routes.SearchSource.ALBUM
import com.weifurry.spotfurry.presentation.routes.SearchSource.CATALOG
import com.weifurry.spotfurry.presentation.routes.SearchSource.LIKED
import com.weifurry.spotfurry.presentation.routes.SearchWindow
import com.weifurry.spotfurry.presentation.routes.libraryBackTarget
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AlbumSearchStateTest {
    private val album = SpotifyLibraryAlbum("a".repeat(22), "小雨", "Moon", 12)
    private val albums = AlbumSearchPage(listOf(album), 20)
    private val songs = TrackSearchPage(emptyList(), null)

    @Test fun catalogChoiceIsLocalUntilSubmittedAndDoesNotChangeWebAccess() {
        val state = MusicSearchState()
        state.submit(ALBUM)
        assertNull(state.window)
        state.edit(" 小雨 ")
        assertNull(state.window)
        state.submitFromKeyboard(web = true, library = true)
        assertEquals(ALBUM, state.window?.source)
        assertEquals("小雨", state.window?.term)
        state.edit("雪")
        state.submitFromKeyboard(web = false, library = false)
        assertNull(state.window)
        state.submitFromKeyboard(web = false, library = true)
        assertEquals(LIKED, state.window?.source)
    }

    @Test fun openingAResultKeepsTheExactSearchWindowAsParent() = runBlocking {
        val state = MusicSearchState(ALBUM)
        state.edit("Moon")
        state.submit(ALBUM, 10)
        val window = requireNotNull(state.window)
        window.load({ true }) { Result.success(albums) }
        assertNull(window.page)
        assertEquals(20, window.nextOffset)
        val detail = requireNotNull(window.albumPage).albums.single()
        assertEquals(LibraryBackTarget.SONG_LIST, libraryBackTarget(Playlists, detail, true))
        assertEquals(LibraryBackTarget.PLAYLISTS, libraryBackTarget(Playlists, detail, false))
        assertSame(window, state.window)
        assertEquals(10, window.offset)
        assertEquals("Moon", state.text)
        window.load({ true }) { error("back must not reload") }
        assertSame(albums, window.albumPage)
        assertEquals(LibraryBackTarget.PARENT, libraryBackTarget(Playlists, Playlists, false))
    }

    @Test fun onlyTheActiveKindAndAccountCanPublish() = runBlocking {
        val state = MusicSearchState(ALBUM)
        state.edit("Moon")
        state.submitFromKeyboard(web = true, library = false)
        val first = requireNotNull(state.window)
        first.load({ state.window === first }) {
            state.submit(CATALOG)
            Result.success(albums)
        }
        assertNull(first.albumPage)
        val second = requireNotNull(state.window)
        second.load({ state.window === second }) { Result.success(songs) }
        assertSame(songs, second.page)
        assertNull(second.albumPage)
        var active = true
        val old = SearchWindow(ALBUM, "rain", 0)
        old.load({ active }) { active = false; Result.success(albums) }
        assertNull(old.albumPage)
        assertNull(old.error)
    }

    @Test fun pagingAndRetryStayInAlbumsEvenOnAnEmptyPage() = runBlocking {
        val state = MusicSearchState(ALBUM)
        state.edit("rain")
        for (invalid in listOf(-10, 4, 1000, Int.MAX_VALUE)) state.submit(ALBUM, invalid)
        assertNull(state.window)
        state.submit(ALBUM, 10)
        val first = requireNotNull(state.window)
        first.load({ true }) { Result.failure(SpotifyApiException(403)) }
        assertTrue(first.error.orEmpty().contains("专辑"))
        first.load({ true }) { error("denial must not auto-retry") }
        state.submit(first.source, first.offset)
        val retry = requireNotNull(state.window)
        assertNotSame(first, retry)
        assertEquals(10, retry.offset)
        retry.load({ true }) { Result.success(AlbumSearchPage(emptyList(), 20)) }
        assertFalse(retry.loading)
        assertNull(retry.error)
        assertEquals(20, retry.nextOffset)
        assertTrue(requireNotNull(retry.albumPage).albums.isEmpty())
        state.submit(ALBUM, 990)
        assertEquals(990, state.window?.offset)
    }

    @Test fun unexpectedKindsDoNotCreateAQueueOrRemainLoading() = runBlocking {
        val albumWindow = SearchWindow(ALBUM, "雨", 0)
        albumWindow.load({ true }) { Result.success(songs) }
        val songWindow = SearchWindow(CATALOG, "雨", 0)
        songWindow.load({ true }) { Result.success(albums) }
        for (window in listOf(albumWindow, songWindow)) {
            assertNull(window.albumPage)
            assertNull(window.page)
            assertNotNull(window.error)
            assertFalse(window.loading)
        }
    }

    @Test fun specificErrorsAreNotMaskedByGenericSearchDenial() = runBlocking {
        for (source in listOf(ALBUM, CATALOG, LIKED)) {
            val window = SearchWindow(source, "private", 0)
            window.load({ true }) { Result.failure(SpotifyApiException(403, Denial.ALLOWLIST)) }
            val message = requireNotNull(window.error)
            assertTrue(message.contains("允许名单"))
            assertFalse(message.contains("private") || message.contains("重新授权"))
        }
    }

    @Test fun shortcutDoesNotMaskDeniedSavedAlbumsOrSuggestSearchForAppWideDenial() {
        assertFalse(SavedAlbumPreview(1, AlbumAccess.LOGIN).offerCatalogSearch)
        assertTrue(SavedAlbumPreview(1, AlbumAccess.PERMISSION).offerCatalogSearch)
        for (denial in Denial.values()) {
            val shelf = SavedAlbumPreview(1, AlbumAccess.READ)
            shelf.complete(requireNotNull(shelf.pending), Result.failure(SpotifyApiException(403, denial)), 1)
            assertNull(shelf.page)
            assertNotNull(shelf.error)
            assertNull(shelf.pending)
            assertEquals(denial == Denial.UNKNOWN || denial == Denial.SCOPE, shelf.offerCatalogSearch)
            shelf.refresh()
            assertFalse(shelf.offerCatalogSearch)
        }
    }
}
