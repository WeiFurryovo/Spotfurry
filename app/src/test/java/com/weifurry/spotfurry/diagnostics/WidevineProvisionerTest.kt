package com.weifurry.spotfurry.diagnostics

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class WidevineProvisionerTest {
    private val events = mutableListOf<String>()
    private val uri = URI("https://provision.example.invalid/device?platform=android")
    private val challenge = "synthetic+/=window"
    private val reply = byteArrayOf(4, 5, 6)
    private var before = WidevineSessionStatus.NEEDS_PROVISIONING
    private var after = WidevineSessionStatus.READY
    private var failureAt = ""
    private var reenter: () -> Unit = {}
    private lateinit var raw: ByteArray
    private lateinit var applied: ByteArray

    private fun step(event: String) {
        events += event
        if (failureAt == event) error("private device info")
    }

    private inner class Device : ProvisionDevice {
        override fun checkSession(): WidevineSessionStatus = before.also { step("check") }
        override fun request(): SystemProvisionRequest {
            step("request")
            reenter()
            raw = challenge.encodeToByteArray()
            return SystemProvisionRequest(uri.toString(), raw)
        }
        override fun applyResponse(response: ByteArray) {
            assertArrayEquals(reply, response)
            applied = response
            step("apply")
        }
        override fun close() = step("release")
    }

    private class Stub(address: URI, var code: Int, val bytes: ByteArray, val size: Long) :
        HttpsURLConnection(address.toURL()) {
        var read = false
        var disconnected = false
        var afterWrite: () -> Unit = {}
        var afterRead: () -> Unit = {}
        val sent = ByteArrayOutputStream()
        override fun getResponseCode() = code.also { afterWrite() }
        override fun getContentLengthLong() = size
        override fun getInputStream() = bytes.inputStream().also { read = true; afterRead() }
        override fun getOutputStream() = sent
        override fun connect() = Unit
        override fun disconnect() { disconnected = true }
        override fun usingProxy() = false
        override fun getCipherSuite() = "test"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    private fun stub(code: Int = 200, bytes: ByteArray = reply, size: Long = -1) = Stub(uri, code, bytes, size)
    private val http = stub()
    private fun transport(connection: Stub = http) = ProvisionTransport(connect = {
        step("post")
        assertEquals(uri, it)
        connection
    }, hasCookies = { false })
    private fun worker(post: ProvisionTransport = transport()) = WidevineProvisioner(
        create = { step("create"); Device() },
        recheck = { step("recheck"); after },
        transfer = post
    )
    private fun request(address: String = uri.toString(), bytes: ByteArray = challenge.encodeToByteArray()) =
        SystemProvisionRequest(address, bytes)

    @Test fun manualActionOnlyForAnIdleUnprovisionedDevice() {
        assertFalse(canProvision(null, false))
        for (status in WidevineSessionStatus.entries) {
            assertEquals(status == WidevineSessionStatus.NEEDS_PROVISIONING, canProvision(status, false))
            assertFalse(canProvision(status, true))
        }
    }

    @Test fun rechecksBeforeNetworkAndSkipsIfReadyOrUnsupportedOrBusy() {
        for (status in WidevineSessionStatus.entries.filterNot { it == WidevineSessionStatus.NEEDS_PROVISIONING }) {
            events.clear()
            before = status
            val outcome = worker().run {} as ProvisionOutcome.Checked
            assertEquals(status, outcome.status)
            assertFalse(outcome.applied)
            assertEquals(listOf("create", "check", "release"), events)
        }
    }

    @Test fun transfersOnceUsingSystemUrlAndReleasesBeforeVerification() {
        val outcome = worker().run {} as ProvisionOutcome.Checked
        assertTrue(outcome.applied)
        assertEquals(WidevineSessionStatus.READY, outcome.status)
        assertEquals(listOf("create", "check", "request", "post", "apply", "release", "recheck"), events)
        assertTrue(raw.all { it == 0.toByte() } && applied.all { it == 0.toByte() })
        assertTrue(http.disconnected)
        assertEquals("POST", http.requestMethod)
        assertEquals("application/json; charset=utf-8", http.getRequestProperty("Content-Type"))
        assertEquals("{\"signedRequest\":\"$challenge\"}", http.sent.toByteArray().decodeToString())
        assertFalse(http.instanceFollowRedirects || http.useCaches)
        assertTrue(http.readTimeout > 0 && http.connectTimeout > 0)
        assertNull(http.getRequestProperty("Authorization"))
        assertNull(http.getRequestProperty("Cookie"))
        assertFalse(request().toString().contains(uri.host))
        assertFalse(request().toString().contains(challenge))
    }

    @Test fun failedRetestNeverCountsAsReadyOrRetries() {
        for (status in WidevineSessionStatus.entries.filterNot { it == WidevineSessionStatus.READY }) {
            events.clear()
            after = status
            val outcome = worker(transport(stub())).run {} as ProvisionOutcome.Checked
            assertTrue(outcome.applied)
            assertEquals(status, outcome.status)
            assertEquals(1, events.count { it == "post" })
            assertEquals("recheck", events.last())
        }
    }

    @Test fun nestedClickDoesNotOpenAnotherSessionOrQueueAnotherRequest() {
        val action = worker()
        reenter = { assertEquals(ProvisionIssue.BUSY, (action.run {} as ProvisionOutcome.Failed).issue) }
        assertEquals(WidevineSessionStatus.READY, (action.run {} as ProvisionOutcome.Checked).status)
        assertEquals(1, events.count { it == "create" })
        assertEquals(1, events.count { it == "post" })
        before = WidevineSessionStatus.READY
        assertFalse((action.run {} as ProvisionOutcome.Checked).applied)
    }

    @Test fun deviceFailuresHaveFixedReasonsAndAlwaysReleaseAcquiredInstances() {
        for ((event, expected) in mapOf("create" to ProvisionIssue.SYSTEM, "check" to ProvisionIssue.SYSTEM,
            "request" to ProvisionIssue.REQUEST, "apply" to ProvisionIssue.APPLY, "release" to ProvisionIssue.VERIFY,
            "recheck" to ProvisionIssue.VERIFY)) {
            failureAt = event
            events.clear()
            val result = worker(transport(stub())).run {} as ProvisionOutcome.Failed
            assertEquals(event, expected, result.issue)
            assertFalse(result.issue.message.contains("private"))
            assertEquals(event, if (event == "create") 0 else 1, events.count { it == "release" })
            if (event == "apply") assertTrue(applied.all { it == 0.toByte() })
        }
    }

    @Test fun cancellationBeforeSendingOrBeforeApplyingDoesNotChangeDevice() {
        for (point in listOf("request", "post", "reply")) {
            events.clear()
            var cancelled = false
            val connection = stub()
            connection.afterRead = { if (point == "reply") cancelled = true }
            val action = worker(transport(connection))
            assertThrows(CancellationException::class.java) {
                action.run { if (cancelled || events.lastOrNull() == point) throw CancellationException() }
            }
            assertEquals("release", events.last())
            assertFalse("apply" in events || "recheck" in events)
            assertTrue(raw.all { it == 0.toByte() })
            if (point == "request") assertFalse("post" in events) else assertTrue(connection.disconnected)
            if (point != "reply") assertEquals(0, connection.sent.size())
        }
    }

    @Test fun unsafeOrMissingSystemUrlCannotOpenNetwork() {
        val blocked = ProvisionTransport(connect = { error("must not open") }, hasCookies = { false })
        for (address in listOf("", "not a url", "http://host.invalid", "https://a@host.invalid/", "file:///bad",
            "https://host.invalid/#bad", "https://host.invalid:444/", "//a.invalid", "https:///onlypath")) {
            val failure = assertThrows(ProvisionFailure::class.java) { blocked.post(request(address)) {} }
            assertEquals(ProvisionIssue.ADDRESS, failure.issue)
        }
    }

    @Test fun rejectsAmbientCookiesAndInvalidRequestBodies() {
        val cookies = ProvisionTransport(connect = { error("must not open") }, hasCookies = { true })
        assertEquals(ProvisionIssue.COOKIES, (worker(cookies).run {} as ProvisionOutcome.Failed).issue)
        for (invalid in listOf(byteArrayOf(), byteArrayOf(34), byteArrayOf(92), byteArrayOf(0), ByteArray(600_000))) {
            assertEquals(ProvisionIssue.REQUEST,
                assertThrows(ProvisionFailure::class.java) { transport().post(request(bytes = invalid)) {} }.issue)
        }
        assertFalse("post" in events)
    }

    @Test fun redirectsAndHttpErrorsNeverReachTheCdmOrTriggerRetries() {
        for (code in listOf(301, 302, 307, 308, 400, 403, 429, 500)) {
            events.clear()
            val connection = stub(code)
            val result = worker(transport(connection)).run {} as ProvisionOutcome.Failed
            assertEquals(if (code < 400) ProvisionIssue.REDIRECT else ProvisionIssue.HTTP, result.issue)
            assertEquals(code, result.code)
            assertTrue(connection.disconnected && !connection.read)
            assertEquals(1, events.count { it == "post" })
            assertFalse("apply" in events)
        }
    }

    @Test fun malformedAndOversizedResponsesNeverGetApplied() {
        for (connection in listOf(stub(size = 0), stub(size = 8), stub(size = 1), stub(size = 600_000),
            stub(bytes = byteArrayOf()), stub(bytes = ByteArray(600_000)))) {
            val result = worker(transport(connection)).run {} as ProvisionOutcome.Failed
            assertEquals(ProvisionIssue.RESPONSE, result.issue)
            assertTrue(connection.disconnected)
        }
        assertFalse("apply" in events)
    }

    @Test fun networkDiagnosticsDoNotExposeExceptionMessages() {
        for ((error, issue) in mapOf(UnknownHostException("private") to ProvisionIssue.DNS,
            SocketTimeoutException("private") to ProvisionIssue.TIMEOUT, SSLHandshakeException("private") to ProvisionIssue.TLS,
            IOException("private") to ProvisionIssue.NETWORK)) {
            val broken = ProvisionTransport(connect = { throw error }, hasCookies = { false })
            val result = worker(broken).run {} as ProvisionOutcome.Failed
            assertEquals(issue, result.issue)
            assertFalse(result.issue.message.contains("private"))
            assertEquals("release", events.last())
        }
    }

    @Test fun elapsedDeadlineAlsoCoversSlowSuccessfulReads() {
        var clock = 0L
        http.afterRead = { clock = 26_000_000_000L }
        val transport = ProvisionTransport(connect = { http }, hasCookies = { false }, clock = { clock })
        assertEquals(ProvisionIssue.TIMEOUT, (worker(transport).run {} as ProvisionOutcome.Failed).issue)
        assertTrue(http.disconnected)
        assertFalse("apply" in events)
    }
}
