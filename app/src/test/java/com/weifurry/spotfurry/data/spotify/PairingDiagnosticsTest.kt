package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.data.auth.PairingFormatError
import com.weifurry.spotfurry.data.auth.PairingHttpClient
import com.weifurry.spotfurry.data.auth.PairingHttpError
import com.weifurry.spotfurry.data.auth.PairingIoError
import com.weifurry.spotfurry.data.auth.PairingStep
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLStreamHandler
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingDiagnosticsTest {
    private val session = SpotifyPairingStartResponse(
        sessionId = "sample", watchSecret = "test-only", code = "ABCD",
        pairUrl = "https://example.org/spotify/pair?s=sample", expiresAt = 1900000000000L,
        pollAfterMs = 2000
    )

    @Test fun distinguishesNetworkErrorsWithoutLeakingMessages() {
        val details = "private-test-marker"
        listOf(
            UnknownHostException(details) to "DNS",
            ConnectException(details) to "CONNECT",
            SSLHandshakeException(details) to "TLS",
            SocketTimeoutException(details) to "TIMEOUT",
            PairingFormatError() to "FORMAT",
            IOException(details) to "IO",
            IllegalArgumentException(details) to "CLIENT"
        ).forEach { (cause, code) ->
            val hint = IllegalStateException(details, cause).pairingHint()
            assertTrue(hint.startsWith("$code ·"))
            assertFalse(hint.contains(details))
        }
    }

    @Test fun samplesUseMidpointAndDetectBothDirectionsOnlyAtThreshold() {
        val base = 1_800_000_000_000L
        assertNull(pairingClockSkew(base, base + 2_000, base + 1_000))
        assertNull(pairingClockSkew(base, base + 2_000, base - 118_999))
        assertNull(pairingClockSkew(base, base + 2_000, base + 120_999))
        assertEquals(PairingClock.FAST, pairingClockSkew(base, base + 2_000, base - 119_000))
        assertEquals(PairingClock.SLOW, pairingClockSkew(base, base + 2_000, base + 121_000))
    }

    @Test fun badOrUnreliableDatesDoNotBlockPairing() {
        val base = 1_800_000_000_000L
        assertNull(pairingClockSkew(base, base, 0))
        assertNull(pairingClockSkew(base, base, -1))
        assertNull(pairingClockSkew(base, base - 1, base + 600_000))
        assertNull(pairingClockSkew(base, base + 15_001, base + 600_000))
    }

    @Test fun clockFailureIsActionableAndNeverTriggersAnotherRequest() {
        for ((direction, label) in listOf(PairingClock.FAST to "快", PairingClock.SLOW to "慢")) {
            val error = IllegalStateException("private-marker", PairingClockError(direction))
            assertTrue(error.pairingHint().contains("CLOCK"))
            assertTrue(error.pairingHint().contains(label))
            assertFalse(error.pairingHint().contains("private-marker"))
            assertFalse(error.needsHealthCheck())
            assertFalse(error.canRetryStatus())
        }
    }

    @Test fun samplesOnlyValidDatesOnSuccessfulResponses() = runBlocking {
        val samples = mutableListOf<Long>()
        for ((status, date) in listOf(200 to 0L, 200 to 1_800_000_000_000L, 503 to 1_800_000_000_000L)) {
            val c = FakeConnection(status, "{}", dateMs = date)
            val endpoint = URL(null, "https://example.org/start", object : URLStreamHandler() {
                override fun openConnection(url: URL) = c
            })
            val result = runCatching {
                PairingHttpClient().requestJson(endpoint, "POST", onServerDate = { samples.add(it) }) { Unit }
            }
            assertEquals(status == 200, result.isSuccess)
            assertTrue(c.disconnected)
        }
        assertEquals(listOf(1_800_000_000_000L), samples)
    }

    @Test fun checksFieldsAndUrlBeforeRendering() {
        assertNull(session.validationHint())
        assertTrue(session.copy(watchSecret = "").validationHint()!!.startsWith("SESSION"))
        assertTrue(session.copy(code = "").validationHint()!!.startsWith("SESSION"))
        assertTrue(session.copy(pollAfterMs = -1).validationHint()!!.startsWith("FORMAT"))
        for (url in listOf("", "http://example.org/", "https:///missing", "https://test@example.org/", "https://example.org/" + "界".repeat(510))) {
            val hint = session.copy(pairUrl = url).validationHint()!!
            assertTrue(hint.startsWith("URL"))
            assertFalse(hint.contains("example.org"))
        }
    }

    @Test fun backendAndSessionMetadataAreValidatedAndRedacted() {
        assertTrue(isValidPairingBackend("https://example.org/auth/"))
        for (url in listOf("http://example.org/", "https://example.org:70000/", "https://user@example.org/", "https://example.org/?secret=yes", "https://example.org/#a")) {
            assertFalse(isValidPairingBackend(url))
        }
        assertTrue(session.copy(code = "not\\nvalid").validationHint() != null)
        assertTrue(session.copy(pairUrl = "https://example.org:65536/").validationHint() != null)
        assertFalse(session.toString().contains(session.watchSecret))
        assertFalse(SpotifyPairingStatusResponse("authorized", accessToken = "sensitive-marker").toString().contains("sensitive-marker"))
    }

    @Test fun noRetriesForAccessDenialsInvalidDataOrCancellation() {
        listOf(PairingHttpError(403, 1010), PairingHttpError(401), PairingHttpError(429),
            PairingHttpError(302), PairingFormatError(), SSLHandshakeException("test"),
            CancellationException("test")).forEach {
            assertFalse(IllegalStateException("test", it).canRetryStatus())
        }
        assertTrue(IllegalStateException(SocketTimeoutException()).canRetryStatus())
        assertTrue(PairingHttpError(503).canRetryStatus())
    }

    @Test fun startPostUsesExplicitEmptyBodyAndAppIdentity() {
        val c = FakeConnection(200, """{"status":"pending","extra":42}""")
        val response = request(c, "POST").getOrThrow()
        assertEquals("pending", response.status)
        assertEquals(0, c.written.size())
        assertEquals(0, c.fixedSize)
        assertEquals("POST", c.requestMethod)
        assertEquals("application/json", c.getRequestProperty("Accept"))
        assertTrue(c.getRequestProperty("User-Agent").startsWith("Spotfurry/"))
        assertNull(c.getRequestProperty("Authorization"))
        assertFalse(c.instanceFollowRedirects)
        assertTrue(c.disconnected)
    }

    @Test fun recognizesCloudflareCodeWithoutExposingResponse() {
        val c = FakeConnection(403, """{"error_code":1010,"detail":"private-test-marker"}""")
        val failure = request(c).exceptionOrNull()!!
        assertTrue(failure.pairingHint().contains("CF 1010"))
        assertTrue(failure.pairingHint().contains("HTTP 403"))
        assertFalse(failure.toString().contains("private-test-marker"))
        assertTrue(c.disconnected)
    }

    @Test fun redirectsAndHtmlDoNotExposeTokensOrPageText() {
        val c = FakeConnection(302, "<html>private-test-marker</html>")
        val error = request(c).exceptionOrNull()!!
        assertEquals("Bearer test-token", c.getRequestProperty("Authorization"))
        assertFalse(c.instanceFollowRedirects)
        assertTrue(error.pairingHint().startsWith("HTTP 302"))
        assertFalse(error.toString().contains("test-token"))
        assertFalse(error.toString().contains("private-test-marker"))
        assertTrue(c.disconnected)
    }

    @Test fun invalidAndOversizeJsonAreSanitized() {
        for (body in listOf("<html>private-test-marker</html>", "{\"accessToken\":\"private-test-marker\"}", "{" + "x".repeat(32768))) {
            val error = request(FakeConnection(200, body)).exceptionOrNull()!!
            assertTrue(error is PairingFormatError)
            assertFalse(error.toString().contains("private-test-marker"))
        }
    }

    @Test fun ioErrorsAreTaggedAtTheFailingOperation() {
        for (step in com.weifurry.spotfurry.data.auth.PairingStep.values()) {
            val c = FakeConnection(200, "{}", step)
            val failure = request(c, "POST").exceptionOrNull()!!
            val wrapped = IllegalStateException("start failed", failure)
            assertEquals("${step.name}-RESET", wrapped.diagnosticCode())
            assertTrue(wrapped.pairingHint().contains("${step.name}-RESET"))
            assertFalse(wrapped.pairingHint().contains("private-test-marker"))
            assertTrue(wrapped.needsHealthCheck())
            assertTrue(c.disconnected)
        }
    }

    @Test fun nestedErrorsOnlyExposeFixedDiagnostics() {
        val cases = listOf(
            UnknownHostException() to "DNS",
            SocketTimeoutException() to "TIMEOUT",
            java.io.EOFException() to "EOF",
            javax.net.ssl.SSLPeerUnverifiedException("private-test-marker") to "CERT",
            SSLHandshakeException("private-test-marker") to "TLS",
            ConnectException("ECONNREFUSED") to "REFUSED",
            IOException("EPIPE") to "PIPE",
            IOException("ENETUNREACH") to "NO-ROUTE",
            java.net.ProtocolException("private-test-marker") to "PROTOCOL",
            java.net.SocketException("private-test-marker") to "SOCKET",
            IOException("private-test-marker") to "IO"
        )
        for ((cause, expected) in cases) {
            val error = PairingIoError(PairingStep.LINK, cause)
            assertEquals("LINK-$expected", error.diagnosticCode())
            assertFalse(error.pairingHint().contains("private-test-marker"))
        }
    }

    @Test fun denialAndCancellationDoNotStartExtraRequests() {
        assertFalse(PairingHttpError(403, 1010).needsHealthCheck())
        assertFalse(PairingHttpError(429).needsHealthCheck())
        assertFalse(IllegalStateException(CancellationException("cancelled")).needsHealthCheck())
        assertFalse(PairingIoError(PairingStep.HEAD, java.net.ProtocolException()).canRetryStatus())
        assertEquals("CF1010", PairingHttpError(403, 1010).diagnosticCode())
        assertEquals("HTTP429", PairingHttpError(429).diagnosticCode())
    }

    @Test fun noStatusLineIsNotAServerErrorCode() {
        val failure = request(FakeConnection(-1, "")).exceptionOrNull()!!
        assertEquals("HEAD-PROTOCOL", failure.diagnosticCode())
        assertFalse(failure.canRetryStatus())
    }

    @Test fun healthOnlyReportsConnectivityAndConfiguration() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        assertEquals("OK", json.healthCode("""{"ok":true,"other":"ignored"}"""))
        assertEquals("OK", json.healthCode("""{"ok":true,"spotifyOAuthConfigured":true}"""))
        assertEquals("NO-OAUTH", json.healthCode("""{"ok":true,"spotifyOAuthConfigured":false}"""))
        assertEquals("NOT-READY", json.healthCode("""{"ok":false}"""))
        assertEquals("CONFIG", runBlocking { SpotifyPairingClient().checkHealth("http://example.org") })
    }

    @Test fun watchConfigTakesPrecedenceOverLegacyOAuth() {
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        assertEquals("OK", json.healthCode("""{"ok":true,"spotifyWatchPkce":true,
            "spotifyOAuthConfigured":false,"spotifyWatchPkceConfigured":true,"spotifyWatchScopesConfigured":true}"""))
        assertEquals("NO-OAUTH", json.healthCode("""{"ok":true,"spotifyOAuthConfigured":true,
            "spotifyWatchPkceConfigured":false,"spotifyWatchScopesConfigured":false}"""))
        assertEquals("SCOPES", json.healthCode("""{"ok":true,"spotifyWatchPkceConfigured":true,
            "spotifyWatchScopesConfigured":false}"""))
    }

    private fun request(c: FakeConnection, method: String = "GET"): Result<SpotifyPairingStatusResponse> = runBlocking {
        val endpoint = URL(null, "https://example.org/pairing", object : URLStreamHandler() {
            override fun openConnection(url: URL) = c
        })
        runCatching {
            PairingHttpClient().requestJson(endpoint, method, if (method == "GET") "test-token" else null) {
                decodeFromString<SpotifyPairingStatusResponse>(it)
            }
        }
    }

    private class FakeConnection(
        private val status: Int,
        private val content: String,
        private val failAt: PairingStep? = null,
        private val dateMs: Long = 0L
    ) : HttpURLConnection(URI("https://example.org/").toURL()) {
        override fun getDate() = dateMs
        val written = ByteArrayOutputStream()
        val fixedSize get() = fixedContentLength
        var disconnected = false

        private fun checkStep(step: PairingStep) {
            if (failAt == step) {
                throw java.net.SocketException("ECONNRESET private-test-marker")
            }
        }

        override fun connect() = checkStep(PairingStep.LINK)
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode(): Int {
            checkStep(PairingStep.HEAD)
            return status
        }
        override fun getInputStream(): ByteArrayInputStream {
            checkStep(PairingStep.BODY)
            return ByteArrayInputStream(content.toByteArray())
        }
        override fun getErrorStream() = inputStream
        override fun getOutputStream(): ByteArrayOutputStream {
            checkStep(PairingStep.SEND)
            return written
        }
    }
}
