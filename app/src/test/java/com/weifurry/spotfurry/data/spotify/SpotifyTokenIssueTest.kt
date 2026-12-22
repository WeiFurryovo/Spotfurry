package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.data.auth.PairingStep
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpotifyTokenIssueTest {
    private val store = object : SpotifySessionStore {
        override val state = SpotifySessionState()
        var saved: SpotifyTokens? = null
        var unreadable = false
        override fun load(): SpotifyTokens? {
            check(!unreadable)
            return saved
        }
        override fun save(tokens: SpotifyTokens) { saved = tokens }
        override fun clear() { saved = null }
    }

    private val reply = SpotifyPairingStatusResponse("authorized", authorizationCode = "fixture-code",
        clientId = "fixture-client", redirectUri = "https://example.invalid/callback")
    private val temporary = SpotifyPairingStatusResponse("authorized", accessToken = "short", expiresIn = 3600)
    private fun session(post: suspend (ByteArray) -> SpotifyOAuthResponse) =
        SpotifySession(store, SpotifyOAuthClient(post), dispatcher = Dispatchers.Unconfined)
    private suspend fun SpotifySession.pair() = acceptPairing(reply, true, "v".repeat(43), false)

    @Test fun failingStageSurvivesSessionWithoutLeakingTheCauseOrReplayingTheCode() = runBlocking {
        for (stage in PairingStep.values()) {
            val connection = FakeTokenConnection(fail = stage)
            var requests = 0
            val account = session { bytes -> requests++; postToken(bytes) { connection } }
            val error = account.pair().exceptionOrNull()!!
            assertEquals(1, requests)
            assertTrue(error.loginHint().startsWith("T-${stage.name}-TIMEOUT"))
            assertFalse(error.loginHint().contains("private-marker"))
            assertFalse(error.toString().contains("private-marker"))
            assertNull(error.cause)
            assertTrue(connection.closed)
            assertTrue(account.offerShortLogin(error))
            assertFalse(account.hasSession())
        }
    }

    @Test fun transportKeepsTheDestinationFixedAndNeverFollowsRedirects() = runBlocking {
        val c = FakeTokenConnection(status = 307)
        val account = session { postToken(it) { c } }
        val error = account.pair().exceptionOrNull()!!
        assertTrue(error.loginHint().startsWith("T-HTTP307"))
        assertFalse(account.offerShortLogin(error))
        assertFalse(c.instanceFollowRedirects)
        assertFalse(c.useCaches)
        assertTrue(c.closed)
        assertEquals("POST", c.requestMethod)
        assertTrue(c.sent.toString("UTF-8").contains("code_verifier="))
    }

    @Test fun separatesTransportFromGrantAndPayloadFailures() = runBlocking {
        val cases = listOf(
            SpotifyOAuthResponse(400, """{"error":"invalid_grant","detail":"private-marker"}""") to "T-GRANT",
            SpotifyOAuthResponse(400, "private-marker") to "T-HTTP400",
            SpotifyOAuthResponse(200, "private-marker") to "T-FORMAT",
            SpotifyOAuthResponse(401, "private-marker") to "T-HTTP401",
            SpotifyOAuthResponse(429, "private-marker") to "T-HTTP429",
            SpotifyOAuthResponse(502, "private-marker") to "T-HTTP502"
        )
        for ((response, label) in cases) {
            val account = session { response }
            val failure = account.pair().exceptionOrNull()!!
            assertTrue(failure.loginHint().startsWith(label))
            assertFalse(failure.loginHint().contains("private-marker"))
            assertFalse(account.offerShortLogin(failure))
            assertNull(failure.cause)
        }
    }

    @Test fun onlyFreshConfirmedLegacyPairingCanUseShortLogin() = runBlocking {
        var requests = 0
        val account = session { bytes ->
            requests++
            postToken(bytes) { throw UnknownHostException("private-marker") }
        }
        val failure = account.pair().exceptionOrNull()!!
        assertTrue(failure.loginHint().startsWith("T-LINK-DNS"))
        assertTrue(account.offerShortLogin(failure))
        assertTrue(account.acceptPairing(temporary, false, "", false).isFailure)
        assertTrue(account.acceptPairing(reply, false, "", true).isFailure)
        assertTrue(account.acceptPairing(temporary, true, "v".repeat(43), true).isFailure)
        assertFalse(account.hasSession())
        account.acceptPairing(temporary, false, "", true).getOrThrow()
        assertTrue(account.hasSession())
        assertFalse(account.canRefresh())
        assertEquals(1, requests)
    }

    @Test fun shortLoginNeverOverwritesRenewableOrUnreadableCredentials() = runBlocking {
        val account = session { throw IOException("private-marker") }
        store.unreadable = true
        val failure = account.pair().exceptionOrNull()!!
        assertFalse(account.offerShortLogin(failure))
        assertTrue(account.acceptPairing(temporary, false, "", true).isFailure)
        store.unreadable = false
        store.saved = SpotifyTokens("original", 12L, "refresh", "client")
        assertTrue(account.canRefresh())
        assertFalse(account.offerShortLogin(failure))
        assertTrue(account.acceptPairing(temporary, false, "", true).isFailure)
        assertTrue(account.acceptLegacy("new", 3600, null, protectRenewable = true).isFailure)
        assertEquals("original", store.saved?.accessToken)
    }

    @Test fun noFallbackOnTlsFailuresOrCancellation() = runBlocking {
        val account = session { form -> postToken(form) { throw SSLHandshakeException("private-marker") } }
        val error = account.pair().exceptionOrNull()!!
        assertTrue(error.loginHint().startsWith("T-LINK-TLS"))
        assertFalse(account.offerShortLogin(error))
        val cancelled = session { form -> postToken(form) { throw CancellationException() } }
        try {
            cancelled.pair()
            throw AssertionError("cancellation swallowed")
        } catch (_: CancellationException) { assertFalse(cancelled.hasSession()) }
    }

    private class FakeTokenConnection(
        val status: Int = 200,
        val fail: PairingStep? = null
    ) : HttpsURLConnection(URI("https://example.invalid/token").toURL()) {
        var closed = false
        val sent = ByteArrayOutputStream()
        private fun enter(step: PairingStep) {
            if (fail == step) throw SocketTimeoutException("private-marker")
        }
        override fun getCipherSuite() = "test-only"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
        override fun usingProxy() = false
        override fun connect() = enter(PairingStep.LINK)
        override fun disconnect() { closed = true }
        override fun getResponseCode(): Int { enter(PairingStep.HEAD); return status }
        override fun getOutputStream(): ByteArrayOutputStream { enter(PairingStep.SEND); return sent }
        override fun getInputStream(): ByteArrayInputStream {
            enter(PairingStep.BODY)
            return ByteArrayInputStream(byteArrayOf())
        }
    }
}
