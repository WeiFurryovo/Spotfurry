package com.weifurry.spotfurry.data.spotify

import com.weifurry.spotfurry.data.auth.PairingFormatError
import com.weifurry.spotfurry.data.auth.PairingHttpClient
import com.weifurry.spotfurry.data.auth.PairingHttpError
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

    private class FakeConnection(private val status: Int, private val content: String) :
        HttpURLConnection(URI("https://example.org/").toURL()) {
        val written = ByteArrayOutputStream()
        val fixedSize get() = fixedContentLength
        var disconnected = false
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getInputStream() = ByteArrayInputStream(content.toByteArray())
        override fun getErrorStream() = inputStream
        override fun getOutputStream() = written
    }
}
