package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.playback.QueueFeed
import com.weifurry.spotfurry.presentation.queueLoader
import com.weifurry.spotfurry.playplay.PlaylistScanReason
import com.weifurry.spotfurry.playplay.PlaylistScanStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryRoutingTest {
    private val store = object : SpotifySessionStore {
        override val state = SpotifySessionState()
        var saved: SpotifyTokens? = SpotifyTokens("fixture", 120_000L)
        var reads = 0
        override fun load() = saved.also { reads++ }
        override fun save(tokens: SpotifyTokens) { saved = tokens }
        override fun clear() { saved = null }
    }
    private var onRefresh: () -> Unit = { throw AssertionError("Unexpected renewal") }
    private val session = SpotifySession(store, SpotifyOAuthClient {
        onRefresh()
        SpotifyOAuthResponse(200, """{"access_token":"new","expires_in":3600,"token_type":"Bearer"}""")
    }, { 0L }, Dispatchers.Unconfined)

    // Equal generation numbers must never make two origins interchangeable.
    private val webBinding = LibraryBinding(LibraryOrigin.WEB, session.accountGeneration())
    private val localBinding = webBinding.copy(origin = LibraryOrigin.LOCAL)
    private val playlists = SpotifyLibraryQuery()
    private val savedAlbums = SpotifyLibraryQuery(SpotifyLibrarySource.SavedAlbums)
    private val empty = SpotifyLibraryPage(emptyList(), 0, null)
    private val local = object : LocalLibrarySource {
        override var generation: Long? = localBinding.generation
        val calls = mutableListOf<SpotifyLibraryQuery>()
        val searches = mutableListOf<Pair<String, Int>>()
        var reply: suspend (SpotifyLibraryQuery) -> Result<SpotifyLibraryPage> = { Result.success(empty) }
        var onSearch: () -> Unit = {}
        override suspend fun load(query: SpotifyLibraryQuery): Result<SpotifyLibraryPage> {
            calls += query
            return reply(query)
        }
        override suspend fun searchTracks(text: String, offset: Int, binding: LibraryBinding): Result<TrackSearchPage> {
            searches += text to offset
            onSearch()
            return Result.success(TrackSearchPage(emptyList(), null, binding))
        }
        override suspend fun searchAlbums(text: String, offset: Int, binding: LibraryBinding): Result<AlbumSearchPage> {
            searches += text to offset
            onSearch()
            return Result.success(AlbumSearchPage(emptyList(), null, binding))
        }
    }
    private val web = object : WebLibraryApi {
        val calls = mutableListOf<SpotifyLibraryQuery>()
        val searches = mutableListOf<Pair<String, Int>>()
        var body = Result.success("""{"items":[],"total":11}""")
        var onSearch: () -> Unit = {}
        override suspend fun libraryGet(accessToken: String, query: SpotifyLibraryQuery): Result<String> {
            calls += query
            return body
        }
        override suspend fun searchTracks(accessToken: String, text: String, offset: Int): Result<TrackSearchPage> {
            searches += text to offset
            onSearch()
            return Result.success(TrackSearchPage(emptyList(), null))
        }
        override suspend fun searchAlbums(accessToken: String, text: String, offset: Int): Result<AlbumSearchPage> {
            searches += text to offset
            onSearch()
            return Result.success(AlbumSearchPage(emptyList(), null))
        }
    }
    private val client = SpotifyLibraryClient(local, web)
    private val reports get() = client.diagnostics.flow.value

    private fun assertChanged(result: Result<*>) {
        assertEquals("CHANGED", (result.exceptionOrNull() as? SpotifySessionException)?.reason)
    }

    @Test fun localPlaylistsAndTracksKeepTheirBindingInBothDirectionsWithoutWebLogin() = runBlocking {
        store.saved = null
        val playlist = SpotifyLibraryPlaylist("p".repeat(22), "Mix", 11)
        local.reply = { query ->
            val next = query.next()?.takeIf { it.offset < 11 }?.copy(binding = null)
            Result.success(SpotifyLibraryPage(emptyList(), 11, next))
        }
        for (query in listOf(playlists, SpotifyLibraryQuery(playlist))) {
            val first = client.bind(session, query)
            assertEquals(query.copy(binding = localBinding), first)
            val page = client.load(session, first).getOrThrow()
            assertEquals(localBinding, page.binding)
            val next = requireNotNull(page.next)
            assertEquals(first, next.previous())
            assertEquals(localBinding, client.load(session, next).getOrThrow().binding)
            assertEquals(listOf(first, next), local.calls.takeLast(2))
        }
        assertEquals(setOf(LibraryRead.PLAYLISTS, LibraryRead.PLAYLIST_TRACKS), reports.keys)
        assertTrue(web.calls.isEmpty())
        assertEquals(0, store.reads)
    }

    @Test fun likedSearchFiltersEachPageLocallyAndRejectsContinuationAfterReplacement() = runBlocking {
        val song = SpotifyLibrarySong("t".repeat(22), "Night", "Sky", true)
        local.reply = { query ->
            val rows = if (query.offset == 0) listOf(song.copy(name = "Day")) else listOf(song)
            Result.success(SpotifyLibraryPage(rows, 11, query.next()?.takeIf { it.offset < 11 }))
        }
        val first = client.searchTracks(session, "sky night", 0, true, null).getOrThrow()
        assertEquals(TrackSearchPage(emptyList(), 10, localBinding), first)
        suspend fun next() = client.searchTracks(session, "sky night", requireNotNull(first.nextOffset), true, first.binding)
        assertEquals(TrackSearchPage(listOf(song), null, localBinding), next().getOrThrow())
        assertEquals(setOf(LibraryRead.LIKES), reports.keys)
        local.generation = localBinding.generation + 1
        assertChanged(next())
        val expected = listOf(0, 10).map { SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs, it, localBinding) }
        assertEquals(expected, local.calls)
        assertTrue(web.calls.isEmpty() && web.searches.isEmpty())
    }

    @Test fun appQueueLoaderUsesTheSameSearchAndCollectionBindingsAsThePicker() = runBlocking {
        val load = queueLoader(session, client)
        val collection = QueueFeed.Library(SpotifyLibraryPlaylist("p".repeat(22), "Mix", 11), localBinding)
        val likes = QueueFeed.Search("private term", true, localBinding)
        val catalog = QueueFeed.Search("catalog", false, localBinding)
        for (feed in listOf(collection, likes, catalog)) {
            val page = load(feed, 10) { true }
            assertEquals(feed.binding, page.feed.binding)
            assertEquals(feed.key, page.sourceKey)
            assertEquals(10, page.offset)
        }
        assertEquals(listOf(collection.source, SpotifyLibrarySource.LikedSongs), local.calls.map { it.source })
        assertEquals(listOf("catalog" to 10), local.searches)
        local.generation = null
        for (feed in listOf(collection, likes, catalog)) assertChanged(runCatching { load(feed, 20) { true } })
        val webCatalog = QueueFeed.Search("catalog", false, webBinding)
        val webPage = load(webCatalog, 10) { true }
        assertEquals(webBinding, webPage.feed.binding)
        assertEquals(listOf("catalog" to 10), web.searches)
        assertTrue(web.calls.isEmpty())
        assertEquals(2, local.calls.size)
        assertEquals(1, local.searches.size)
    }

    @Test fun aCursorCannotSkipTheNextPageOrPointAtAnotherCollection() = runBlocking {
        for (next in listOf(playlists.copy(offset = 20), SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs, 10))) {
            local.reply = { Result.success(empty.copy(next = next)) }
            val failure = client.load(session, playlists).exceptionOrNull() as SpotifySessionException
            assertEquals("DATA", failure.reason)
        }
        assertEquals(LibraryStatus.DATA, reports[LibraryRead.PLAYLISTS]?.status)
    }

    @Test fun foreignPageOrContinuationIsRejectedInsteadOfRelabelled() = runBlocking {
        val foreignNext = playlists.copy(offset = 10, binding = webBinding)
        for (page in listOf(empty.copy(binding = webBinding), empty.copy(next = foreignNext))) {
            local.reply = { Result.success(page) }
            assertChanged(client.load(session, playlists))
        }
        assertEquals(2, local.calls.size)
        assertTrue(web.calls.isEmpty())
    }

    @Test fun albumsAndCatalogSearchUseLocalWhenAvailableAndFallBackToWebOtherwise() = runBlocking {
        val album = SpotifyLibraryQuery(SpotifyLibraryAlbum("a".repeat(22), "LP", "Band", 11))
        local.reply = { query -> Result.success(SpotifyLibraryPage(emptyList(), 11, query.next())) }
        for (query in listOf(savedAlbums, album)) {
            val page = client.load(session, query).getOrThrow()
            assertEquals(localBinding, page.binding)
            assertEquals(query.copy(binding = localBinding).next(), page.next)
        }
        assertEquals(localBinding, client.searchTracks(session, "song", 10, false, null).getOrThrow().binding)
        assertEquals(localBinding, client.searchAlbums(session, "record", 20, null).getOrThrow().binding)
        assertEquals(listOf(savedAlbums, album).map { it.copy(binding = localBinding) }, local.calls)
        assertEquals(listOf("song" to 10, "record" to 20), local.searches)
        assertTrue(web.calls.isEmpty() && web.searches.isEmpty())
        val reads = setOf(LibraryRead.SAVED_ALBUMS, LibraryRead.ALBUM_TRACKS, LibraryRead.TRACK_SEARCH, LibraryRead.ALBUM_SEARCH)
        assertEquals(reads.associateWith { LibraryReport(LibraryOrigin.LOCAL, LibraryStatus.OK) }, reports)

        local.generation = null
        for (query in listOf(savedAlbums, album)) {
            val page = client.load(session, query).getOrThrow()
            assertEquals(webBinding, page.binding)
            assertEquals(query.copy(binding = webBinding).next(), page.next)
        }
        assertEquals(webBinding, client.searchTracks(session, "song", 10, false, null).getOrThrow().binding)
        assertEquals(webBinding, client.searchAlbums(session, "record", 20, null).getOrThrow().binding)
        assertEquals(listOf(savedAlbums, album).map { it.copy(binding = webBinding) }, web.calls)
        assertEquals(listOf("song" to 10, "record" to 20), web.searches)
        assertEquals(reads.associateWith { LibraryReport(LibraryOrigin.WEB, LibraryStatus.OK) }, reports)
    }

    @Test fun webPagesCannotSilentlyMoveToLocalEvenWithEqualGeneration() = runBlocking {
        local.generation = null
        val next = requireNotNull(client.load(session, playlists).getOrThrow().next)
        assertEquals(webBinding, next.binding)
        local.generation = localBinding.generation
        assertChanged(client.load(session, client.bind(session, next)))
        assertEquals(1, web.calls.size)
        assertTrue(local.calls.isEmpty())
    }

    @Test fun webOnlyClientRejectsLocalBindingsBeforeAuthorization() = runBlocking {
        val webOnly = SpotifyLibraryClient(api = web)
        assertChanged(webOnly.load(session, playlists.copy(binding = localBinding)))
        assertChanged(webOnly.searchTracks(session, "song", 10, true, localBinding))
        assertChanged(webOnly.searchTracks(session, "song", 10, false, localBinding))
        assertChanged(webOnly.searchAlbums(session, "album", 10, localBinding))
        assertEquals(0, store.reads)
        assertTrue(web.calls.isEmpty() && web.searches.isEmpty() && webOnly.diagnostics.flow.value.isEmpty())
    }

    @Test fun boundHeadersCannotReappearAfterChangingTheirOwner() {
        val playlist = client.bind(session, playlists)
        val albums = client.bind(session, savedAlbums)
        val owner = client.accounts(session)
        assertTrue(owner.accepts(playlist) && owner.accepts(albums))
        assertFalse(owner.copy(local = null).accepts(playlist))
        assertFalse(owner.copy(local = 42L).accepts(playlist))
        assertFalse(owner.copy(local = null).accepts(albums))
        assertFalse(owner.copy(local = 42L).accepts(albums))
        val webAlbums = savedAlbums.copy(binding = webBinding)
        assertTrue(owner.copy(local = null).accepts(webAlbums))
        assertFalse(owner.copy(web = owner.web + 1, local = null).accepts(webAlbums))
    }

    @Test fun localLogoutDuringReadDiscardsThePageAndDoesNotRetryOnWeb() = runBlocking {
        local.reply = { local.generation = null; Result.success(empty) }
        assertChanged(client.load(session, playlists))
        assertEquals(1, local.calls.size)
        assertTrue(web.calls.isEmpty() && reports.isEmpty())
    }

    @Test fun localLoginDuringWebRenewalStopsDispatchToEitherTransport() = runBlocking {
        local.generation = null
        store.saved = SpotifyTokens("old", 0L, "refresh", "client")
        onRefresh = { local.generation = localBinding.generation }
        assertChanged(client.load(session, playlists))
        assertEquals("new", store.saved?.accessToken)
        assertTrue(local.calls.isEmpty() && web.calls.isEmpty() && reports.isEmpty())
    }

    @Test fun staleSearchResultsAreNotReportedAfterLogoutOrNavigation() = runBlocking {
        local.generation = null
        var current = true
        web.onSearch = { current = false }
        assertChanged(client.searchTracks(session, "song", 0, false, null) { current })
        web.onSearch = { session.clear() }
        assertChanged(client.searchAlbums(session, "album", 0, null))
        assertEquals(2, web.searches.size)
        assertTrue(reports.isEmpty())
    }

    @Test fun emptyDirectoryAndAlbumDenialDoNotHideLocalLikes() = runBlocking {
        val likes = SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs)
        val songs = listOf("a", "b").map { SpotifyLibrarySong(it.repeat(22), "Track", "Artist", true) }
        local.reply = { query ->
            when (query.source) {
                SpotifyLibrarySource.Playlists -> Result.success(empty.copy(scan = PlaylistScanStats(0, 0, 1, 0, PlaylistScanReason.TOTAL)))
                SpotifyLibrarySource.LikedSongs -> Result.success(SpotifyLibraryPage(songs, songs.size, null))
                SpotifyLibrarySource.SavedAlbums -> Result.failure(SpotifyApiException(403))
                else -> error("Unexpected local read")
            }
        }
        assertTrue(client.load(session, playlists).getOrThrow().emptyFirstPage)
        val failure = client.load(session, savedAlbums).exceptionOrNull()
        assertEquals("Spotify 拒绝读取专辑（403）", requireNotNull(failure).spotifyAlbumHint())
        assertEquals(songs, client.load(session, likes).getOrThrow().entries)
        assertTrue(web.calls.isEmpty())
        assertEquals(listOf(playlists.source, savedAlbums.source, likes.source), local.calls.map { it.source })
        assertEquals(LibraryStatus.OK, reports[LibraryRead.PLAYLISTS]?.status)
        assertEquals(LibraryStatus.OK, reports[LibraryRead.LIKES]?.status)
        assertEquals(403, reports[LibraryRead.SAVED_ALBUMS]?.http)
    }

    @Test fun denialsAreReturnedOnceOnTheSelectedTransport() = runBlocking {
        val forbidden = SpotifyApiException(403)
        local.reply = { Result.failure(forbidden) }
        assertSame(forbidden, client.load(session, playlists).exceptionOrNull())
        assertEquals(listOf(playlists.copy(binding = localBinding)), local.calls)
        assertEquals(LibraryReport(LibraryOrigin.LOCAL, LibraryStatus.HTTP, 403), reports[LibraryRead.PLAYLISTS])
        local.generation = null
        val limited = SpotifyApiException(429)
        web.body = Result.failure(limited)
        assertSame(limited, client.load(session, savedAlbums).exceptionOrNull())
        assertEquals(listOf(savedAlbums.copy(binding = webBinding)), web.calls)
        assertEquals(LibraryReport(LibraryOrigin.WEB, LibraryStatus.HTTP, 429), reports[LibraryRead.SAVED_ALBUMS])
    }

    @Test fun hashStaleLocalFailureReportsStaleStatus() = runBlocking {
        local.reply = { Result.failure(SpotifySessionException("HASH_STALE")) }
        val err = client.load(session, savedAlbums).exceptionOrNull() as SpotifySessionException
        assertEquals("HASH_STALE", err.reason)
        assertEquals(LibraryReport(LibraryOrigin.LOCAL, LibraryStatus.STALE), reports[LibraryRead.SAVED_ALBUMS])
    }

    @Test fun lateSuccessCannotOverwriteNewerFailureOrExposeFailureText() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        local.reply = { gate.await(); Result.success(empty) }
        val old = async(start = CoroutineStart.UNDISPATCHED) { client.load(session, playlists) }
        local.reply = { Result.failure(IllegalStateException("private-user https://example.invalid/private")) }
        assertTrue(client.load(session, playlists).isFailure)
        gate.complete(Unit)
        old.await()
        assertEquals(mapOf(LibraryRead.PLAYLISTS to LibraryReport(LibraryOrigin.LOCAL, LibraryStatus.FAILED)), reports)
        assertFalse(reports.toString().contains("private"))
    }

    @Test fun scanDiagnosticsKeepOnlyCountersAndResetInvalidatesOutstandingTickets() = runBlocking {
        val stats = PlaylistScanStats(30, 1, 3, null, PlaylistScanReason.PAGE_LIMIT)
        val row = SpotifyLibraryPlaylist("x".repeat(22), "private-title", null)
        local.reply = { Result.success(SpotifyLibraryPage(listOf(row), null, null, scan = stats)) }
        assertTrue(client.load(session, playlists).getOrThrow().limited)
        val owner = client.accounts(session)
        val diagnostics = client.diagnostics
        val pending = diagnostics.begin(owner, LibraryRead.LIKES)
        assertEquals(LibraryReport(LibraryOrigin.LOCAL, LibraryStatus.LIMITED, scan = stats), reports[LibraryRead.PLAYLISTS])
        assertFalse(reports.toString().contains(row.name))
        diagnostics.resetIfChanged(owner.copy(local = null))
        assertTrue(reports.isEmpty())
        diagnostics.resetIfChanged(owner)
        diagnostics.finish(pending, owner, Result.success(empty))
        assertTrue(reports.isEmpty())
    }

    @Test fun cancellationNeverBecomesAReportEvenIfLocalReturnsSuccess() = runBlocking {
        local.reply = { currentCoroutineContext().cancel(); Result.success(empty) }
        val read = launch {
            client.load(session, playlists)
            throw AssertionError("Cancelled local read returned normally")
        }
        read.join()
        assertTrue(read.isCancelled)
        local.generation = null
        val cancelled = CancellationException("cancelled web read")
        web.body = Result.failure(cancelled)
        try {
            client.load(session, savedAlbums)
            throw AssertionError("Cancelled Web read returned normally")
        } catch (e: CancellationException) {
            assertSame(cancelled, e)
        }
        assertTrue(reports.isEmpty())
    }
}
