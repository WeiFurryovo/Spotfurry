package com.weifurry.spotfurry.widevine

import com.weifurry.spotfurry.audio.LocalDocument
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

class WidevineLicenseTest {
    private val input = WidevineInput.selected(LocalDocument.selected("content://test/doc/1", null),
        "https://license.example.invalid/one")!!
    private val bytes = byteArrayOf(1, 2, 3)

    @Test fun postsOnlyTheOpaqueTestMessageWithoutWebAccountHeaders() {
        val http = Stub()
        val client = WidevineLicense(input) { http }
        assertArrayEquals(byteArrayOf(4), client.request(bytes))
        assertArrayEquals(bytes, http.sent.toByteArray())
        assertEquals("POST", http.requestMethod)
        assertFalse(http.instanceFollowRedirects || http.useCaches)
        assertNull(http.getRequestProperty("Cookie"))
        assertNull(http.getRequestProperty("Authorization"))
        assertEquals("application/octet-stream", http.getRequestProperty("Content-Type"))
        assertTrue(http.disconnected)
    }

    @Test fun errorsAndRedirectsDoNotReadTheBodyOrRetry() {
        for (code in listOf(301, 302, 307, 308, 400, 401, 403, 429, 503)) {
            val http = Stub(code)
            var opens = 0
            val client = WidevineLicense(input) { opens++; http }
            assertThrows(IOException::class.java) { client.request(bytes) }
            assertEquals(1, opens)
            assertFalse(http.read)
            assertTrue(http.disconnected)
        }
    }

    @Test fun boundsBothKnownAndUnknownLengthResponses() {
        for (length in listOf(-1L, 600_000L)) {
            val http = Stub(reply = ByteArray(600_000), length = length)
            assertThrows(IOException::class.java) { WidevineLicense(input) { http }.request(bytes) }
            assertEquals(length < 0, http.read)
            assertTrue(http.disconnected)
        }
        assertThrows(IOException::class.java) { WidevineLicense(input) { Stub(reply = byteArrayOf()) }.request(bytes) }
    }

    @Test fun closingWhileReceivingDiscardsTheReplyAndBlocksSubsequentRequests() {
        val http = Stub()
        var opens = 0
        val client = WidevineLicense(input) { opens++; http }
        http.onRead = { client.close() }
        assertThrows(IOException::class.java) { client.request(bytes) }
        assertTrue(http.disconnected)
        assertThrows(IOException::class.java) { client.request(bytes) }
        assertEquals(1, opens)
    }

    @Test fun invalidRequestsNeverOpenAConnection() {
        val client = WidevineLicense(input) { error("unexpected network access") }
        assertThrows(IOException::class.java) { client.request(byteArrayOf()) }
        assertThrows(IOException::class.java) { client.request(ByteArray(600_000)) }
        client.close()
        assertThrows(IOException::class.java) { client.request(bytes) }
    }

    private class Stub(val status: Int = 200, val reply: ByteArray = byteArrayOf(4), val length: Long = -1) :
        HttpsURLConnection(URI("https://license.example.invalid/one").toURL()) {
        val sent = ByteArrayOutputStream()
        var read = false
        var disconnected = false
        var onRead: () -> Unit = {}
        override fun getResponseCode() = status
        override fun getContentLengthLong() = length
        override fun getInputStream() = reply.inputStream().also { read = true; onRead() }
        override fun getOutputStream() = sent
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun connect() = Unit
        override fun getCipherSuite() = "test"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }
}
