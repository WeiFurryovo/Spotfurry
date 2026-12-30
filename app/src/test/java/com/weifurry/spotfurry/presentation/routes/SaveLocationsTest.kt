package com.weifurry.spotfurry.presentation.routes

import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPlaylist
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionState
import com.weifurry.spotfurry.data.spotify.SpotifySessionStore
import com.weifurry.spotfurry.data.spotify.SpotifyTokens
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SaveLocationsTest {
    private val url = "https://open.spotify.com/track/" + "a".repeat(22)
    private val playlist = SpotifyLibraryPlaylist("b".repeat(22), "Morning", 10, isPublic = false)
    private val active = { true }
    private val read = "user-library-read"
    private val write = "user-library-modify"
    private val edit = "playlist-modify-private"

    private fun session(scopes: Set<String>?) = SpotifySession(object : SpotifySessionStore {
        override val state = SpotifySessionState()
        override fun load() = SpotifyTokens("test", Long.MAX_VALUE, scopes = scopes)
        override fun save(tokens: SpotifyTokens) = Unit
        override fun clear() = Unit
    }, dispatcher = Dispatchers.Unconfined)

    @Test
    fun unknownOrUnrelatedScopesNeverAuthorizeAReadOrWrite() = runBlocking {
        for (scopes in listOf<Set<String>?>(null, emptySet(), setOf("playlist-read-private", "$write-extra"))) {
            val saves = TrackSaves(session(scopes), 0, url)
            saves.read(active) { throw AssertionError("unexpected read") }
            assertNotNull(saves.add(null, active) { throw AssertionError("unexpected like") })
            assertNotNull(saves.add(playlist, active) { throw AssertionError("unexpected playlist write") })
            assertFalse(saves.confirmed(null))
            assertFalse(saves.confirmed(playlist))
        }
    }

    @Test
    fun invalidTrackAndInactivePlayerNeverSendRequests() = runBlocking {
        val account = session(setOf(read, write, edit))
        for (track in listOf(url, "$url?other", "spotify:track:123")) {
            val saves = TrackSaves(account, 0, track)
            val allowed = { track != url }
            saves.read(allowed) { throw AssertionError("unexpected read") }
            saves.add(null, allowed) { throw AssertionError("unexpected like") }
            saves.add(playlist, allowed) { throw AssertionError("unexpected playlist write") }
            assertFalse(saves.confirmed(null))
            assertFalse(saves.confirmed(playlist))
        }
    }

    @Test
    fun readOnlyAccountCanSeeAnExistingLikeButCannotChangeIt() = runBlocking {
        val saves = TrackSaves(session(setOf(read)), 0, url)
        saves.read(active) { Result.success(true) }
        assertTrue(saves.confirmed(null))
        saves.add(null, active) { throw AssertionError("no unlike or duplicate write") }
        assertNotNull(saves.add(playlist, active) { throw AssertionError("no playlist write") })
        assertTrue(saves.confirmed(null))
    }

    @Test
    fun likeRequiresSuccessAndAnOlderReadCannotUndoIt() = runBlocking {
        val saves = TrackSaves(session(setOf(read, write)), 0, url)
        val gate = CompletableDeferred<Unit>()
        val slowRead = async(start = CoroutineStart.UNDISPATCHED) {
            saves.read(active) { gate.await(); Result.success(false) }
        }
        assertNotNull(saves.add(null, active) { Result.failure(SpotifyApiException(403)) })
        assertFalse(saves.confirmed(null))
        assertNull(saves.add(null, active) { Result.success(Unit) })
        gate.complete(Unit)
        slowRead.await()
        assertTrue(saves.confirmed(null))
        assertFalse(saves.confirmed(playlist))
    }

    @Test
    fun visibilityAndWriteScopeMustAgreeEvenWhenTheButtonIsBypassed() = runBlocking {
        val publish = "playlist-modify-public"
        for (grant in listOf(edit, publish)) {
            val saves = TrackSaves(session(setOf(grant)), 0, url)
            for (visibility in listOf(null, grant == edit)) {
                val other = playlist.copy(isPublic = visibility)
                assertNotNull(saves.add(other, active) { throw AssertionError("wrong playlist scope") })
                assertFalse(saves.confirmed(other))
            }
        }
        val both = TrackSaves(session(setOf(edit, publish)), 0, url)
        val unknown = playlist.copy(isPublic = null)
        assertNull(both.add(unknown, active) { Result.success(Unit) })
        assertTrue(both.confirmed(unknown))
    }

    @Test
    fun eachPlaylistScopeAllowsAnAttemptButOnlyConfirmedIdsAreMarked() = runBlocking {
        for (grant in listOf(edit, "playlist-modify-public")) {
            val playlist = this@SaveLocationsTest.playlist.copy(isPublic = grant != edit)
            val saves = TrackSaves(session(setOf(grant)), 0, url)
            assertNotNull(saves.add(playlist, active) { Result.failure(SpotifyApiException(403)) })
            assertFalse(saves.confirmed(playlist))
            val gate = CompletableDeferred<Unit>()
            val adding = async(start = CoroutineStart.UNDISPATCHED) {
                saves.add(playlist, active) { gate.await(); Result.success(Unit) }
            }
            assertEquals(playlist.id, saves.pending)
            assertFalse(saves.confirmed(playlist))
            saves.add(playlist, active) { throw AssertionError("duplicate request in flight") }
            gate.complete(Unit)
            adding.await()
            assertNull(saves.pending)
            assertTrue(saves.confirmed(playlist))
            saves.add(playlist.copy(name = "Renamed"), active) { throw AssertionError("duplicate request after success") }
            assertFalse(saves.confirmed(playlist.copy(id = "c".repeat(22))))
            assertFalse(saves.confirmed(null))
        }
    }

    @Test
    fun accountSwitchDropsLateSuccessAndInvalidatesOldActions() = runBlocking {
        val account = session(setOf(read, write, edit))
        val old = TrackSaves(account, account.accountGeneration(), url)
        old.add(playlist, active) { account.clear(); Result.success(Unit) }
        assertFalse(old.current())
        assertFalse(old.confirmed(playlist))
        old.read(active) { throw AssertionError("stale reader") }
        old.add(null, active) { throw AssertionError("stale writer") }
        assertFalse(TrackSaves(account, account.accountGeneration(), url).confirmed(playlist))
    }

    @Test
    fun localTrackSavesUsesLocalRevisionAndDropsStaleWritesOnSwitch() = runBlocking {
        var rev: Long? = 7L
        val saves = LocalTrackSaves({ rev }, 7L, url)
        assertTrue(saves.current())
        saves.read(active) { Result.success(false) }
        assertFalse(saves.confirmed(null))
        assertNull(saves.add(null, active) { Result.success(Unit) })
        assertTrue(saves.confirmed(null))
        saves.markExisting(setOf(playlist.id))
        assertTrue(saves.confirmed(playlist))
        saves.add(playlist, active) { throw AssertionError("already in playlist") }
        val other = playlist.copy(id = "d".repeat(22))
        val staleErr = saves.add(other, active) {
            rev = 8L
            Result.success(Unit)
        }
        assertNull(staleErr)
        assertFalse(saves.current())
        assertFalse(saves.confirmed(other))
        saves.read(active) { throw AssertionError("stale local read") }
        assertNull(saves.add(other, active) { throw AssertionError("stale local write") })
    }
}
