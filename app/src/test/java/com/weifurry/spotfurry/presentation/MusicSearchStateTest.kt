package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.LikedSongs
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.Playlists
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.TrackSearchPage
import com.weifurry.spotfurry.presentation.routes.LibraryBackTarget
import com.weifurry.spotfurry.presentation.routes.MusicSearchState
import com.weifurry.spotfurry.presentation.routes.SearchSource.CATALOG
import com.weifurry.spotfurry.presentation.routes.SearchSource.LIKED
import com.weifurry.spotfurry.presentation.routes.SearchWindow
import com.weifurry.spotfurry.presentation.routes.libraryBackTarget
import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.matchLikedSongs
import com.weifurry.spotfurry.presentation.routes.matchesPlayback
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class MusicSearchStateTest {
    private val song = SpotifyLibrarySong("a".repeat(22), "小雨", "MoOn", true)
    private val page = TrackSearchPage(listOf(song), 10)

    @Test fun editsStayLocalAndSameFrameKeyboardSubmitUsesLastCharacter() {
        val state = MusicSearchState()
        state.edit("  \n ")
        state.submit(CATALOG)
        assertNull(state.window)
        state.edit("小")
        state.edit("小雨 🎵 ")
        assertNull(state.window)
        state.submitFromKeyboard(web = true, library = true)
        val first = requireNotNull(state.window)
        assertEquals("小雨 🎵", first.term)
        assertEquals(CATALOG, first.source)
        state.submitFromKeyboard(web = true, library = true)
        state.submit(CATALOG)
        assertSame(first, state.window)
        state.edit("")
        assertNull(state.window)
        assertEquals("", state.text)
    }

    @Test fun keyboardCannotStartACatalogQueryWithoutWebLogin() {
        val state = MusicSearchState()
        state.edit("rain")
        state.submitFromKeyboard(web = false, library = false)
        assertNull(state.window)
        state.submitFromKeyboard(web = false, library = true)
        assertEquals(LIKED, state.window?.source)
    }

    @Test fun pastedTextCannotSplitAnEmojiOrIntroduceInvalidControlCharacters() {
        val state = MusicSearchState()
        state.edit("雪\n晴\t天")
        assertEquals("雪 晴 天", state.text)
        state.edit("\uDC00")
        assertEquals("雪 晴 天", state.text)
        state.edit("a".repeat(79) + "🎵")
        assertEquals("a".repeat(79), state.text)
        state.edit("🎵".repeat(42))
        assertEquals("🎵".repeat(40), state.text)
    }

    @Test fun returningToIdenticalTextDoesNotResurrectAnOldRequest() = runBlocking {
        val state = MusicSearchState()
        state.edit("小雨")
        state.submit(CATALOG)
        val old = requireNotNull(state.window)
        old.load({ state.window === old }) {
            state.edit("")
            state.edit("小雨")
            state.submit(CATALOG)
            Result.success(page)
        }
        assertNotSame(old, state.window)
        assertNull(old.page)
        assertNull(state.window?.page)
        assertTrue(requireNotNull(state.window).loading)
    }

    @Test fun leavingOrChangingAccountDropsBothSuccessAndFailure() = runBlocking {
        for (result in listOf(Result.success(page), Result.failure(SpotifyApiException(403)))) {
            val window = SearchWindow(CATALOG, "小雨", 0)
            var account = 1L
            window.load({ account == 1L }) {
                account++
                result
            }
            assertNull(window.page)
            assertNull(window.error)
            window.load({ account == 1L }) { error("stale request reached the network") }
        }
    }

    @Test fun onlyAnExplicitRetryReplacesAnErrorAndAnEmptySuccessIsNotAnError() = runBlocking {
        val state = MusicSearchState()
        state.edit("小雨")
        state.submit(CATALOG)
        val first = requireNotNull(state.window)
        first.load({ true }) { Result.failure(SpotifyApiException(403)) }
        assertTrue(first.error.orEmpty().contains("403"))
        assertFalse(first.loading)
        assertNull(first.page)
        first.load({ true }) { error("automatic retry") }
        state.submit(CATALOG)
        val retry = requireNotNull(state.window)
        assertNotSame(first, retry)
        retry.load({ true }) { Result.success(TrackSearchPage(emptyList(), null)) }
        assertTrue(requireNotNull(retry.page).songs.isEmpty())
        assertNull(retry.error)
    }

    @Test fun failuresAreActionableAndNeverEchoSensitiveText() = runBlocking {
        for ((failure, hint) in listOf(
            SpotifyApiException(429) to "请求过多", SpotifyApiException(401) to "登录",
            SpotifySessionException("DATA") to "格式异常", SpotifySessionException("SCOPE") to "授权",
            IllegalStateException("private-query") to "网络"
        )) {
            val window = SearchWindow(CATALOG, "小雨", 0)
            window.load({ true }) { throw failure }
            assertFalse(window.loading)
            assertTrue(window.error.orEmpty().contains(hint))
            assertFalse(window.error.orEmpty().contains("private-query"))
        }
    }

    @Test fun timeoutReleasesSpinnerButCancelledCompositionCannotPublish() = runBlocking {
        val window = SearchWindow(CATALOG, "小雨", 0)
        val work = launch(start = CoroutineStart.UNDISPATCHED) {
            window.load({ true }) {
                try { CompletableDeferred<Unit>().await() }
                finally { withContext(NonCancellable) { /* transport cleanup */ } }
                Result.success(page)
            }
        }
        work.cancelAndJoin()
        assertTrue(work.isCancelled)
        assertTrue(window.loading)
        window.load({ true }) { withTimeout(0) { Result.success(page) } }
        assertFalse(window.loading)
        assertTrue(window.error.orEmpty().contains("超时"))
    }

    @Test fun searchWindowUsesWholePagesAndDoesNotPrefetch() = runBlocking {
        val state = MusicSearchState()
        state.edit("雨")
        for (invalid in listOf(-10, 1, 1000, Int.MAX_VALUE)) state.submit(CATALOG, invalid)
        assertNull(state.window)
        state.submit(CATALOG)
        val first = requireNotNull(state.window)
        first.load({ true }) { Result.success(page) }
        first.load({ true }) { error("automatic second request") }
        assertSame(first, state.window)
        state.submit(CATALOG, requireNotNull(first.page?.nextOffset))
        assertEquals(10, state.window?.offset)
        assertNull(state.window?.page)
        assertEquals("雨", state.window?.term)
    }

    @Test fun paginationAndRetryKeepTheOriginalSearchAccountEvenAfterAnEmptyResult() = runBlocking {
        val local = LibraryBinding(LibraryOrigin.LOCAL, 4L)
        val web = LibraryBinding(LibraryOrigin.WEB, 4L)
        var active = local
        val state = MusicSearchState { active }
        state.edit("雨")
        state.submit(LIKED)
        val first = requireNotNull(state.window)
        assertEquals(local, first.binding)
        first.load({ true }) { Result.success(TrackSearchPage(emptyList(), 10, local)) }
        active = web
        state.submit(LIKED, 10)
        val second = requireNotNull(state.window)
        assertEquals(local, second.binding)
        second.load({ true }) { Result.success(page.copy(binding = web)) }
        assertNull(second.page)
        assertTrue(second.error.orEmpty().contains("来源"))
        state.submit(LIKED, 10)
        assertEquals(local, state.window?.binding)
        state.submit(CATALOG)
        assertEquals(web, state.window?.binding)
    }

    @Test fun likedFilterChecksTitleAndArtistInOnePageEvenIfNoRowsMatch() {
        val other = song.copy(id = "b".repeat(22), name = "雪", playable = false)
        val liked = SpotifyLibraryPage(listOf(null, song, other), 15, SpotifyLibraryQuery(LikedSongs, 10))
        assertEquals(page, liked.matchLikedSongs("  mOOn   雨  "))
        assertEquals(listOf(other), liked.matchLikedSongs("雪").songs)
        assertEquals(TrackSearchPage(emptyList(), 10), liked.matchLikedSongs("海"))
    }

    @Test fun chooserAndPlaylistReturnToExistingSearchAndOnlyActiveSongIsHighlighted() = runBlocking {
        val state = MusicSearchState()
        state.edit("小雨")
        state.submit(CATALOG)
        val window = requireNotNull(state.window)
        window.load({ true }) { Result.success(page) }
        val chosen = requireNotNull(window.page).songs.single()
        assertEquals(LibraryBackTarget.SONG_LIST, libraryBackTarget(Playlists, Playlists, true))
        assertTrue(chosen.matchesPlayback(song.webUrl))
        val playlist = SpotifyLibraryPlaylist("c".repeat(22), "雨", 1)
        assertFalse(chosen.matchesPlayback(playlist.webUrl))
        assertEquals(LibraryBackTarget.PLAYLISTS, libraryBackTarget(Playlists, playlist, false))
        assertSame(page, state.window?.page)
        assertEquals(LibraryBackTarget.PARENT, libraryBackTarget(Playlists, Playlists, false))
    }
}
