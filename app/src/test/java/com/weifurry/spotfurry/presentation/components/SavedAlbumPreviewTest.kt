package com.weifurry.spotfurry.presentation.components

import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryAlbum
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.SavedAlbums
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.spotifyAlbumHint
import org.junit.Assert.*
import org.junit.Test

class SavedAlbumPreviewTest {
    private val store = SavedAlbumStore()
    private val shelf = store.forAccount(1L, AlbumAccess.READ)
    private val albums = (1..4).map { SpotifyLibraryAlbum(it.toString().repeat(22), "唱片$it", "歌手", 8) }
    private val first = SpotifyLibraryQuery(SavedAlbums)
    private val page = SpotifyLibraryPage(albums + albums.first(), 9, first.next())

    @Test fun albumsAppearIndependentlyOfEmptyPlaylistsAndOnlyThreeArePreviewed() {
        val playlists = HomePlaylistShelf(1, 42L, true)
        playlists.complete(requireNotNull(playlists.requested), Result.success(SpotifyLibraryPage(emptyList(), 0, null)))
        assertNull(playlists.requested)
        assertTrue(playlists.playlists.isEmpty())
        assertEquals(first, shelf.pending)
        shelf.complete(requireNotNull(shelf.pending), Result.success(page), 0L)
        assertEquals(albums.take(3), shelf.preview)
        assertEquals(5, shelf.page?.entries?.size)
        assertEquals(5, shelf.page?.next?.offset)
        assertSame(shelf, store.forAccount(1L, AlbumAccess.READ))
        assertNull(shelf.pending)
    }

    @Test fun signedOutAndMissingScopeDoNotRequestAnythingOrClaimTheCollectionIsEmpty() {
        assertEquals(AlbumAccess.READ, albumAccess(true, null))
        assertEquals(AlbumAccess.READ, albumAccess(true, setOf("user-library-read")))
        assertEquals(AlbumAccess.LOGIN, albumAccess(false, setOf("user-library-read")))
        assertEquals(AlbumAccess.PERMISSION, albumAccess(true, setOf("playlist-read-private")))
        for (access in listOf(AlbumAccess.LOGIN, AlbumAccess.PERMISSION)) {
            val other = store.forAccount(1L, access)
            other.refresh()
            assertNull(other.pending)
            assertNull(other.page)
            assertNotNull(other.error)
        }
    }

    @Test fun staleAndDuplicateResponsesCannotReplaceARefreshOrFollowASwitchedAccount() {
        val old = requireNotNull(shelf.pending)
        shelf.complete(old, Result.success(page), 100L)
        shelf.refreshIfStale(60_099L)
        assertNull(shelf.pending)
        shelf.refreshIfStale(60_100L)
        val refresh = requireNotNull(shelf.pending)
        assertNotSame(old, refresh)
        shelf.refresh()
        shelf.complete(old, Result.failure(SpotifyApiException(403)), 61_000L)
        assertSame(refresh, shelf.pending)
        assertNull(shelf.error)
        val different = store.forAccount(2L, AlbumAccess.READ)
        different.complete(refresh, Result.success(page), 61_000L)
        assertTrue(different.preview.isEmpty())
        assertNotSame(shelf, different)
        assertEquals(first, different.pending)
    }

    @Test fun refreshAfterAddingAnAlbumReplacesAnEmptyPreview() {
        shelf.complete(requireNotNull(shelf.pending), Result.success(SpotifyLibraryPage(emptyList(), 0, null)), 0L)
        assertTrue(shelf.preview.isEmpty())
        assertNull(shelf.error)
        shelf.refresh()
        shelf.complete(requireNotNull(shelf.pending), Result.success(page), 1000L)
        assertEquals(albums.first(), shelf.preview.first())
    }

    @Test fun temporaryFailureRecoversOnReturnButDoesNotRetryInALoop() {
        for (cause in listOf(SpotifySessionException("NETWORK"), SpotifyApiException(503))) {
            val cached = SavedAlbumPreview(1, AlbumAccess.READ)
            cached.complete(requireNotNull(cached.pending), Result.success(page), 0L)
            cached.refresh()
            cached.complete(requireNotNull(cached.pending), Result.failure(cause), 1_000L)
            assertNotNull(cached.error)
            assertEquals(albums.take(3), cached.preview)
            cached.refreshIfStale(2_000L)
            assertNull(cached.pending)
            cached.refreshIfStale(61_000L)
            assertEquals(first, cached.pending)
            assertNull(cached.error)
        }
    }

    @Test fun permissionFailureIsNotAnEmptyPageAndDoesNotTriggerAnAutomaticRetry() {
        shelf.complete(requireNotNull(shelf.pending), Result.failure(SpotifyApiException(403)), 1L)
        assertTrue(shelf.error.orEmpty().contains("专辑（403）"))
        assertNull(shelf.page)
        shelf.refreshIfStale(100_000L)
        assertNull(shelf.pending)
        assertTrue(SpotifySessionException("SCOPE").spotifyAlbumHint().contains("授权"))
        assertTrue(SpotifyApiException(429).spotifyAlbumHint().contains("请求过多"))
        assertTrue(SpotifySessionException("HASH_STALE").spotifyAlbumHint().contains("过期"))
        shelf.refresh()
        assertEquals(first, shelf.pending)
        assertNull(shelf.error)
    }

    @Test fun localDesktopAuthorizationAllowsAlbumsWithoutWebLoginAndSeparatesRevisions() {
        assertEquals(AlbumAccess.READ, albumAccess(signedIn = false, scopes = null, localAuthorized = true))
        assertEquals(AlbumAccess.READ, albumAccess(signedIn = true, scopes = emptySet(), localAuthorized = true))
        val localOne = store.forAccount(1L, AlbumAccess.READ, localRevision = 10L)
        assertSame(localOne, store.forAccount(1L, AlbumAccess.READ, localRevision = 10L))
        val localTwo = store.forAccount(1L, AlbumAccess.READ, localRevision = 11L)
        assertNotSame(localOne, localTwo)
        val webFallback = store.forAccount(1L, AlbumAccess.READ, localRevision = null)
        assertNotSame(localTwo, webFallback)
    }
}
