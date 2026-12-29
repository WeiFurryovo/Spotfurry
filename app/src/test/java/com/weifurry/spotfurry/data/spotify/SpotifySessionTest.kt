package com.weifurry.spotfurry.data.spotify

import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifySessionTest {
    private var now = 10_000L
    private val store = MemoryStore()
    private val forms = mutableListOf<String>()
    private val verifier = "v".repeat(43)
    private val redirect = "https://example.invalid/callback"
    private val grant = SpotifyOAuthResponse(200, """{
        "access_token":"new","refresh_token":"rotated","token_type":"Bearer",
        "scope":"read write","expires_in":3600,"irrelevant":true
    }""")
    private var reply: suspend () -> SpotifyOAuthResponse = { grant }

    private fun session() = SpotifySession(
        store,
        SpotifyOAuthClient { forms += it.decodeToString(); reply() },
        { now },
        Dispatchers.Unconfined
    )

    private fun renewable(ttl: Long = 120_000L) {
        store.saved = SpotifyTokens("old", now + ttl, "first", "client", setOf("read"))
    }

    private suspend fun SpotifySession.login() = acceptCode("a+b&c", "client", redirect, verifier)
    private suspend fun SpotifySession.read() = authorized("read") { Result.success(it) }

    private fun assertReason(reason: String, result: Result<*>) {
        val failure = result.exceptionOrNull()
        assertEquals(reason, (failure as? SpotifySessionException)?.reason)
        assertNull(failure?.cause)
    }

    @Test
    fun pkceUsesFreshUnpaddedBase64UrlS256AndRedactsVerifier() {
        val pkce = SpotifyPkce()
        assertTrue(pkce.verifier.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertTrue(pkce.challenge.matches(Regex("[A-Za-z0-9_-]{43}")))
        assertNotEquals(pkce.verifier, SpotifyPkce().verifier)
        assertArrayEquals(
            MessageDigest.getInstance("SHA-256").digest(pkce.verifier.encodeToByteArray()),
            Base64.getUrlDecoder().decode(pkce.challenge)
        )
        assertFalse(pkce.toString().contains(pkce.verifier))
    }

    @Test
    fun exchangeAndEarlyRefreshUsePublicClientAndPreserveOmittedFields() = runBlocking {
        val session = session()
        session.login().getOrThrow()
        assertEquals(
            "grant_type=authorization_code&code=a%2Bb%26c&client_id=client&" +
                "redirect_uri=https%3A%2F%2Fexample.invalid%2Fcallback&code_verifier=$verifier",
            forms.single()
        )
        assertTrue(session.canRefresh())
        assertEquals("new", session.read().getOrThrow())
        assertEquals(1, forms.size)
        now += 3_541_000L
        reply = { SpotifyOAuthResponse(200, """{"access_token":"next","expires_in":3600,"token_type":"Bearer"}""") }
        assertEquals("next", session.read().getOrThrow())
        assertEquals("grant_type=refresh_token&client_id=client&refresh_token=rotated", forms.last())
        assertEquals("rotated", store.saved?.refreshToken)
        assertEquals(setOf("read", "write"), session.grantedScopes())
    }

    @Test
    fun catalogMetadataNeedsALoginButNoAdditionalScopesAndKeepsTypedFailures() = runBlocking {
        val loggedOut = session()
        assertReason("LOGIN", loggedOut.authorized<Unit>("") { error("must not query without login") })
        val signedIn = SpotifySession(MemoryStore().apply {
            saved = SpotifyTokens("test", now + 120_000L, scopes = emptySet())
        }, nowMillis = { now }, dispatcher = Dispatchers.Unconfined)
        val empty = TrackSearchPage(emptyList(), null)
        assertSame(empty, signedIn.authorized("") { Result.success(empty) }.getOrThrow())
        assertReason("DATA", signedIn.authorized<Unit>("") { Result.failure(SpotifySessionException("DATA")) })
        val denied = SpotifyApiException(403)
        assertSame(denied, signedIn.authorized<Unit>("") { Result.failure(denied) }.exceptionOrNull())
        assertReason("SCOPE", signedIn.authorized<Unit>("user-library-read") { error("missing scope") })
        assertTrue(forms.isEmpty())
    }

    @Test
    fun legacyUnknownScopeAndShortLivedAccessAreUsableButNeverRenewed() = runBlocking {
        store.saved = SpotifyTokens("legacy", now + 1000)
        val session = session()
        assertTrue(session.hasSession())
        assertNull(session.grantedScopes())
        assertFalse(session.canRefresh())
        assertEquals("legacy", session.read().getOrThrow())
        now += 1000
        assertFalse(session.hasSession())
        assertReason("EXPIRED", session.read())
        assertReason("LOGIN", session.read())
        session.acceptLegacy("short", 15, "").getOrThrow()
        assertNull(session.grantedScopes())
        assertReason("EXPIRED", session.authorized<Unit>("read") { Result.failure(SpotifyApiException(401)) })
        assertTrue(forms.isEmpty())
    }

    @Test
    fun knownMissingScopePreventsBothRefreshAndPlaybackAndIsRecheckedAfterRotation() = runBlocking {
        renewable(0)
        val session = session()
        assertReason("SCOPE", session.authorized<Unit>("write") { throw AssertionError() })
        assertTrue(forms.isEmpty())
        reply = { SpotifyOAuthResponse(200, grant.body.replace("read write", "write")) }
        assertReason("SCOPE", session.authorized<Unit>("read") { throw AssertionError() })
        assertEquals(setOf("write"), session.grantedScopes())
        assertTrue(session.hasSession())
    }

    @Test
    fun wrapped401RefreshesAndReplaysOnlyOnceEvenIfRejectedAgain() = runBlocking {
        renewable()
        val sent = mutableListOf<String>()
        val session = session()
        val result = session.authorized<Unit>("read") {
            sent += it
            Result.failure(IllegalStateException("wrapper", SpotifyApiException(401)))
        }
        assertReason("EXPIRED", result)
        assertEquals(listOf("old", "new"), sent)
        assertEquals(1, forms.size)
        assertFalse(session.hasSession())
    }

    @Test
    fun forbiddenRateLimitAndServerErrorsAreNeverReplayed() = runBlocking {
        renewable()
        val session = session()
        var calls = 0
        for (status in listOf(403, 429, 503)) {
            val error = SpotifyApiException(status)
            val result = session.authorized<Unit>("read") {
                calls++
                throw IllegalStateException(error)
            }
            assertSame(error, result.exceptionOrNull())
        }
        assertEquals(3, calls)
        assertTrue(forms.isEmpty())
        assertTrue(session.hasSession())
    }

    @Test
    fun failedCodeOrStorageDoesNotReplaceAnExistingLogin() = runBlocking {
        renewable()
        val session = session()
        for (invalid in listOf(
            SpotifyOAuthResponse(400, """{"error":"invalid_grant"}"""),
            SpotifyOAuthResponse(307, grant.body),
            SpotifyOAuthResponse(200, """{"access_token":"redact-me"}"""),
            SpotifyOAuthResponse(200, grant.body.replace("Bearer", "Unknown"))
        )) {
            reply = { invalid }
            assertReason("OAUTH", session.login())
        }
        store.failWrites = true
        reply = { grant }
        assertReason("STORAGE", session.login())
        assertReason("OAUTH", session.acceptLegacy("bad\rtoken", 60, null))
        assertEquals("old", session.read().getOrThrow())
        assertTrue(session.canRefresh())
    }

    @Test
    fun transientStorageFailureRetriesPersistenceInsteadOfSpendingRotatedTokenAgain() = runBlocking {
        renewable(-1)
        val session = session()
        store.failWrites = true
        assertReason("STORAGE", session.read())
        assertEquals("first", store.saved?.refreshToken)
        store.failWrites = false
        assertEquals("new", session.read().getOrThrow())
        assertEquals("rotated", store.saved?.refreshToken)
        assertEquals(1, forms.size)
    }

    @Test
    fun onlyDefinitiveRefreshRejectionInvalidatesSession() = runBlocking {
        renewable(-1)
        val session = session()
        assertTrue(session.hasSession())
        reply = { throw IOException("do not leak") }
        assertReason("NETWORK", session.read())
        for ((status, reason) in listOf(429 to "RATE_LIMIT", 502 to "NETWORK", 400 to "OAUTH", 401 to "OAUTH")) {
            reply = { SpotifyOAuthResponse(status, """{"error":"invalid_client"}""") }
            assertReason(reason, session.read())
            assertEquals("first", store.saved?.refreshToken)
        }
        reply = { SpotifyOAuthResponse(400, """{"error":"invalid_grant"}""") }
        assertReason("EXPIRED", session.read())
        assertNull(store.saved)
        assertFalse(session.hasSession())
    }

    @Test
    fun concurrent401sIncludingLateRejectionShareOneRotationAcrossSessions() = runBlocking {
        renewable()
        val gate = CompletableDeferred<Unit>()
        val late = CompletableDeferred<Unit>()
        reply = { gate.await(); grant }
        suspend fun send(wait: Boolean) = session().authorized("read") {
            if (it == "old") {
                if (wait) late.await()
                Result.failure(SpotifyApiException(401))
            } else Result.success(it)
        }
        val delayed = async(start = CoroutineStart.UNDISPATCHED) { send(true) }
        val requests = List(8) { async(start = CoroutineStart.UNDISPATCHED) { send(false) } }
        gate.complete(Unit)
        requests.forEach { assertEquals("new", it.await().getOrThrow()) }
        late.complete(Unit)
        assertEquals("new", delayed.await().getOrThrow())
        assertEquals(1, forms.size)
        assertEquals("rotated", store.saved?.refreshToken)
    }

    @Test
    fun concurrentExpiredRequestsShareFailureButNextRequestCanTryAgain() = runBlocking {
        renewable(-1)
        val gate = CompletableDeferred<Unit>()
        reply = { gate.await(); throw IOException() }
        val reads = List(6) { async(start = CoroutineStart.UNDISPATCHED) { session().read() } }
        gate.complete(Unit)
        reads.forEach { assertReason("NETWORK", it.await()) }
        assertEquals(1, forms.size)
        reply = { grant }
        assertEquals("new", session().read().getOrThrow())
        assertEquals(2, forms.size)
    }

    @Test
    fun logoutBlocksLateRefreshAndLateExchange() = runBlocking {
        renewable(-1)
        val gate = CompletableDeferred<Unit>()
        reply = { gate.await(); grant }
        val refresh = async(start = CoroutineStart.UNDISPATCHED) { session().read() }
        val login = async(start = CoroutineStart.UNDISPATCHED) { session().login() }
        session().clear()
        gate.complete(Unit)
        assertReason("CHANGED", refresh.await())
        assertReason("CHANGED", login.await())
        assertNull(store.saved)
    }

    @Test
    fun accountChangeDiscardsOldSuccessAndNeverReplaysOldCommand() = runBlocking {
        renewable()
        val gate = CompletableDeferred<Unit>()
        val calls = mutableListOf<String>()
        val pending = listOf(Result.success(Unit), Result.failure<Unit>(SpotifyApiException(401))).map { result ->
            async(start = CoroutineStart.UNDISPATCHED) {
                session().authorized("read") { calls += it; gate.await(); result }
            }
        }
        session().acceptLegacy("different", 180, "read").getOrThrow()
        gate.complete(Unit)
        pending.forEach { assertReason("CHANGED", it.await()) }
        assertEquals(listOf("old", "old"), calls)
        assertEquals("different", store.saved?.accessToken)
        assertFalse(session().canRefresh())
        assertTrue(forms.isEmpty())
    }

    @Test
    fun cancellationIsNotAnAuthenticationFailure() = runBlocking {
        renewable()
        val session = session()
        val cancellation = CancellationException("cancel")
        try {
            session.authorized<Unit>("read") { Result.failure(IllegalStateException(cancellation)) }
            throw AssertionError("cancelled request returned normally")
        } catch (e: CancellationException) {
            assertSame(cancellation, e)
        }
        now += 130_000L
        reply = { throw cancellation }
        try {
            session.read()
            throw AssertionError("cancelled refresh returned normally")
        } catch (_: CancellationException) {
            assertTrue(session.canRefresh())
        }
        reply = { grant }
        assertEquals("new", session.read().getOrThrow())
    }

    @Test fun accountGenerationSurvivesRefreshAndChangesOnLoginAndExit() = runBlocking {
        renewable(ttl = 1_000L)
        val initial = session().accountGeneration()
        session().read().getOrThrow()
        assertEquals(initial, session().accountGeneration())
        session().login().getOrThrow()
        val signedIn = session().accountGeneration()
        assertNotEquals(initial, signedIn)
        session().clear()
        assertNotEquals(signedIn, session().accountGeneration())
    }

    @Test fun selectionObserversSeeReplacementAndLogoutButNotRefresh() = runBlocking {
        renewable(ttl = 1_000L)
        val observer = session().accountChanges
        val first = observer.value
        session().read().getOrThrow()
        assertEquals(first, observer.value)
        session().login().getOrThrow()
        assertEquals(first + 1L, observer.value)
        store.failWrites = true
        assertTrue(session().login().isFailure)
        assertEquals(first + 1L, observer.value)
        store.failWrites = false
        session().clear()
        assertEquals(first + 2L, observer.value)
    }

    private class MemoryStore : SpotifySessionStore {
        override val state = SpotifySessionState()
        var saved: SpotifyTokens? = null
        var failWrites = false
        override fun load() = saved
        override fun save(tokens: SpotifyTokens) {
            check(!failWrites)
            saved = tokens
        }
        override fun clear() { saved = null }
    }
}
