package com.weifurry.spotfurry.data.applemusic

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ApplePairingTest {
    private val now = 1_900_000_000_000L
    private val session = AppleMusicPairingStartResponse(
        sessionId = "sample", watchSecret = "private-marker", code = "AB-1234",
        pairUrl = "https://example.org/pair?id=sample", expiresAt = now + 5_000, pollAfterMs = 2_000
    )
    private val authorized = AppleMusicPairingStatusResponse(
        status = "authorized", musicUserToken = "user-marker", developerToken = "developer-marker"
    )

    @Test fun rejectsUnsafeBackendAndQrBeforeUse() {
        assertTrue(isApplePairingBackend("https://example.org/auth/"))
        assertFalse(isApplePairingBackend("https://example.org/?debug=true"))
        assertFalse(isApplePairingBackend("https://example.org/#fragment"))
        for (url in listOf("", " ", "http://example.org/", "https:///missing", "https://user@example.org/",
            "https://example.org:70000/", "https://example.org/bad url", "https://example.org/" + "界".repeat(500))) {
            assertFalse(isApplePairingBackend(url))
            assertSame(ApplePairingState.Invalid, session.copy(pairUrl = url).initialState(now))
        }
    }

    @Test fun validatesSessionAndExpiryBeforeShowingQr() {
        assertTrue(session.initialState(now) is ApplePairingState.Pending)
        assertSame(ApplePairingState.Expired, session.initialState(session.expiresAt))
        assertSame(ApplePairingState.Failed, null.initialState(now))
        for (invalid in listOf(session.copy(sessionId = ""), session.copy(watchSecret = " "),
            session.copy(code = ""), session.copy(code = "line\nbreak"), session.copy(pollAfterMs = 0))) {
            assertSame(ApplePairingState.Invalid, invalid.initialState(now))
        }
    }

    @Test fun pendingMayShortenButNeverExtendTheDeadline() {
        val pending = session.initialState(now) as ApplePairingState.Pending
        val later = AppleMusicPairingStatusResponse("pending", expiresAt = now + 10_000)
        val sooner = later.copy(expiresAt = now + 1_000)
        assertSame(pending, pending.afterPoll(later, now) { error("unexpected write") })
        val updated = pending.afterPoll(sooner, now) { error("unexpected write") } as ApplePairingState.Pending
        assertEquals(now + 1_000, updated.session.expiresAt)
        val expired = updated.afterPoll(authorized, now + 1_000) { error("late token write") }
        assertSame(ApplePairingState.Expired, expired)
    }

    @Test fun onlyValidAndTimelyAuthorizationWritesAToken() {
        val pending = session.initialState(now) as ApplePairingState.Pending
        val saved = mutableListOf<String>()
        for ((response, expected) in listOf(
            null to ApplePairingState.Failed,
            authorized.copy(status = "expired") to ApplePairingState.Expired,
            authorized.copy(expiresAt = now) to ApplePairingState.Expired,
            authorized.copy(status = "unknown-marker") to ApplePairingState.Invalid,
            authorized.copy(error = "server-marker") to ApplePairingState.Invalid,
            authorized.copy(musicUserToken = " ") to ApplePairingState.Invalid,
            authorized to ApplePairingState.Authorized
        )) {
            val result = pending.afterPoll(response, now) { saved.add(it) }
            assertSame(expected, result)
            assertFalse(result is ApplePairingState.Pending)
        }
        assertEquals(listOf("user-marker"), saved)
    }

    @Test fun masksServerDataAndPreservesCancellation() {
        assertFalse(session.toString().contains("marker"))
        assertFalse(authorized.copy(error = "server-marker").toString().contains("marker"))
        val failure = runBlocking {
            pairingRequest<Unit>("fixed") { throw IOException("server-marker") }.exceptionOrNull()!!
        }
        assertEquals("fixed", failure.message)
        assertNull(failure.cause)
        assertThrows(CancellationException::class.java) {
            runBlocking { pairingRequest<Unit>("fixed") { throw CancellationException("cancelled") } }
        }
    }
}
