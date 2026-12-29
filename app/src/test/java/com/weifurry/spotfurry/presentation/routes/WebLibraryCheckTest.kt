package com.weifurry.spotfurry.presentation.routes

import com.weifurry.spotfurry.data.spotify.Denial
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.Playlists
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource.SavedAlbums
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.SpotifySessionState
import com.weifurry.spotfurry.data.spotify.SpotifySessionStore
import com.weifurry.spotfurry.data.spotify.SpotifyTokens
import com.weifurry.spotfurry.data.spotify.spotifyAlbumHint
import com.weifurry.spotfurry.data.spotify.spotifyLibraryHint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class WebLibraryCheckTest {
    private val active = { true }
    private val empty = Result.success("""{"items":[],"total":0}""")
    private val albums = SpotifyLibraryQuery(SavedAlbums)
    private val playlists = SpotifyLibraryQuery(Playlists)

    private fun session(scopes: Set<String>? = null) = SpotifySession(object : SpotifySessionStore {
        override val state = SpotifySessionState()
        override fun load() = SpotifyTokens("test", Long.MAX_VALUE, scopes = scopes)
        override fun save(tokens: SpotifyTokens) = Unit
        override fun clear() = Unit
    }, dispatcher = Dispatchers.Unconfined)

    @Test
    fun unknownScopesAllowOnlyManualFirstPagesAndKeepNoMetadata() = runBlocking {
        val check = WebLibraryCheck(session(), 0)
        assertNull(check.pending)
        assertNull(check.report)
        check.start()
        val request = check.pending!!
        check.start()
        assertSame(request, check.pending)
        val calls = mutableListOf<SpotifyLibraryQuery>()
        check.execute(request, active) { _, query ->
            calls += query
            if (query == albums) Result.success("""{"items":[{"album":{"id":"${"a".repeat(22)}","name":"private"}}],"total":100,"next":"ignored"}""")
            else empty
        }
        assertEquals(listOf(albums, playlists), calls)
        assertNull(check.pending)
        assertEquals(WebLibraryCheck.Status("可读"), check.report?.albums)
        assertEquals(WebLibraryCheck.Status("可读（空）"), check.report?.playlists)
        check.execute(request, active) { _, _ -> throw AssertionError("completed check replayed") }
    }

    @Test
    fun unreadableRowsAndNonZeroTotalsDoNotImplyAnEmptyLibrary() = runBlocking {
        val check = WebLibraryCheck(session(), 0)
        check.start()
        check.execute(check.pending!!, active) { _, query ->
            if (query == albums) Result.success("""{"items":[],"total":1}""")
            else Result.success("""{"items":[null],"total":1}""")
        }
        val message = WebLibraryCheck.Status("可读 · 本页无可用项")
        assertEquals(WebLibraryCheck.Report(message, message), check.report)
    }

    @Test
    fun knownMissingScopesDoNotSendUnauthorizedGets() = runBlocking {
        for (scopes in listOf(emptySet(), setOf(albums.requiredScope), setOf(playlists.requiredScope))) {
            val check = WebLibraryCheck(session(scopes), 0)
            check.start()
            val calls = mutableListOf<SpotifyLibraryQuery>()
            check.execute(check.pending!!, active) { _, query -> calls += query; empty }
            assertEquals(listOf(albums, playlists).filter { it.requiredScope in scopes }, calls)
            assertEquals(albums.requiredScope !in scopes, check.report!!.albums.failed)
            assertEquals(playlists.requiredScope !in scopes, check.report!!.playlists!!.failed)
        }
    }

    @Test
    fun localDenialAndMalformedPagesUseLibraryHintsNotResponseText() = runBlocking {
        val check = WebLibraryCheck(session(), 0)
        val denial = SpotifyApiException(403)
        check.start()
        check.execute(check.pending!!, active) { _, query ->
            if (query == albums) Result.failure(denial) else Result.success("private invalid body")
        }
        val report = check.report!!
        assertEquals(WebLibraryCheck.Status(denial.spotifyAlbumHint(), true), report.albums)
        assertEquals(WebLibraryCheck.Status(SpotifySessionException("DATA").spotifyLibraryHint(), true), report.playlists)
        assertFalse(report.toString().contains("private"))
    }

    @Test
    fun twoUnexplained403sAreShownTogetherWithoutAnotherRequest() = runBlocking {
        val check = WebLibraryCheck(session(setOf(albums.requiredScope, playlists.requiredScope)), 0)
        check.start()
        val calls = mutableListOf<SpotifyLibraryQuery>()
        check.execute(check.pending!!, active) { _, query ->
            calls += query
            Result.failure(IllegalStateException("private response", SpotifyApiException(403)))
        }
        val denied = requireNotNull(check.report)
        assertTrue(denied.sharedDenial)
        assertFalse(denied.toString().contains("private response"))
        assertEquals(listOf(albums, playlists), calls)
        check.start()
        assertNull(check.report)
        check.execute(check.pending!!, active) { _, _ -> empty }
        assertFalse(requireNotNull(check.report).sharedDenial)
    }

    @Test
    fun oneDenialOrAnExplicitReasonMustNotTriggerTheSharedHint() = runBlocking {
        for (other in listOf(null, SpotifyApiException(403, Denial.SCOPE),
            SpotifyApiException(403, Denial.ALLOWLIST), SpotifyApiException(429), SpotifySessionException("NETWORK"))) {
            for (deniedQuery in listOf(albums, playlists)) {
                val check = WebLibraryCheck(session(), 0)
                check.start()
                check.execute(check.pending!!, active) { _, query ->
                    when {
                        query == deniedQuery -> Result.failure(SpotifyApiException(403))
                        other != null -> Result.failure(other)
                        else -> empty
                    }
                }
                assertFalse(requireNotNull(check.report).sharedDenial)
            }
        }
    }

    @Test
    fun globalErrorsStopAfterAlbumsWithoutRetry() = runBlocking {
        for (failure in listOf(
            SpotifyApiException(429), SpotifyApiException(403, Denial.ALLOWLIST), SpotifyApiException(503),
            SpotifySessionException("RATE_LIMIT"), SpotifySessionException("NETWORK"),
            SpotifySessionException("LOGIN"), SpotifySessionException("EXPIRED")
        )) {
            val check = WebLibraryCheck(session(), 0)
            check.start()
            val calls = mutableListOf<SpotifyLibraryQuery>()
            check.execute(check.pending!!, active) { _, query -> calls += query; Result.failure(failure) }
            assertEquals(listOf(albums), calls)
            assertEquals(WebLibraryCheck.Status(failure.spotifyAlbumHint(), true), check.report!!.albums)
            assertNull(check.report!!.playlists)
        }
    }

    @Test
    fun expiredAccountCannotReplayOrPublishAnOldCheck() = runBlocking {
        val account = session()
        val check = WebLibraryCheck(account, account.accountGeneration())
        check.start()
        var calls = 0
        check.execute(check.pending!!, active) { _, _ -> calls++; Result.failure(SpotifyApiException(401)) }
        assertFalse(account.hasSession())
        assertEquals(1, calls)
        assertNull(check.report)
        check.start()
        assertNull(check.pending)
    }

    @Test
    fun leavingPageOrSwitchingAccountsDropsEitherResponseAndStopsFurtherReads() = runBlocking {
        for (stopAt in listOf(albums, playlists)) for (switch in listOf(false, true)) {
            val account = session()
            val check = WebLibraryCheck(account, account.accountGeneration())
            var foreground = true
            check.start()
            val calls = mutableListOf<SpotifyLibraryQuery>()
            check.execute(check.pending!!, { foreground }) { _, query ->
                calls += query
                if (query == stopAt) {
                    if (switch) account.clear() else foreground = false
                }
                empty
            }
            assertEquals(if (stopAt == albums) listOf(albums) else listOf(albums, playlists), calls)
            assertNull(check.report)
            assertNull(check.pending)
        }
    }

    @Test
    fun pauseInvalidatesSlowReadEvenIfResumedBeforeCompletion() = runBlocking {
        val check = WebLibraryCheck(session(), 0)
        check.start()
        val gate = CompletableDeferred<Unit>()
        val old = async(start = CoroutineStart.UNDISPATCHED) {
            check.execute(check.pending!!, active) { _, query ->
                assertEquals(albums, query)
                gate.await()
                empty
            }
        }
        check.cancel()
        assertNull(check.pending)
        check.start()
        val next = check.pending!!
        gate.complete(Unit)
        old.await()
        assertNull(check.report)
        assertSame(next, check.pending)
        check.execute(next, { false }) { _, _ -> throw AssertionError("background request") }
        assertNull(check.pending)
    }
}
