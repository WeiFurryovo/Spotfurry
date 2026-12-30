package com.weifurry.spotfurry.playplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopRotationTest {
    private val original = PlayPlayDesktopCredentials(
        clientId = "test-client",
        refreshToken = "old-refresh",
        dpopPrivateKeyPem = "test-key",
        accessToken = "old-access",
        expiresAtMillis = 1L,
        accountGeneration = 7L
    )
    private val renewed = original.copy(
        refreshToken = "new-refresh", accessToken = "new-access", expiresAtMillis = 2L
    )

    private class Backing(var record: PlayPlayDesktopCredentials?) {
        var enabled = true
        val events = mutableListOf<Pair<Boolean, Boolean>>()
    }

    private class FakeStore(private val backing: Backing) : PlayPlayDesktopStore() {
        override fun isEnabled() = backing.enabled
        override fun loadCredentials() = backing.record?.copy()
        override fun writeEnabled(enabled: Boolean) { backing.enabled = enabled }
        override fun writeCredentials(credentials: PlayPlayDesktopCredentials) { backing.record = credentials }
        override fun removeCredentials() { backing.record = null }
        override fun onChanged(enabled: Boolean, authorized: Boolean) {
            backing.events.add(enabled to authorized)
        }
    }

    private val backing = Backing(original)
    private val store = FakeStore(backing)
    private val other = FakeStore(backing)

    @Test
    fun normalRotationIsSilentAndOnlyOneRefreshWins() {
        val first = checkNotNull(store.loadSnapshot())
        val second = checkNotNull(other.loadSnapshot())
        assertTrue(store.rotateCredentials(first, renewed))
        assertFalse(other.rotateCredentials(second, renewed.copy(accessToken = "late")))
        assertEquals(renewed, other.loadCredentials())
        assertTrue(backing.events.isEmpty())
    }

    @Test
    fun rejectsDifferentGenerationOrChangedRecordEvenWithoutNotification() {
        val pending = checkNotNull(store.loadSnapshot())
        assertFalse(store.rotateCredentials(pending, renewed.copy(accountGeneration = 8L)))
        assertEquals(original, backing.record)
        val newer = original.copy(accessToken = "different")
        backing.record = newer
        assertFalse(store.rotateCredentials(pending, renewed))
        assertEquals(newer, backing.record)
        assertTrue(backing.events.isEmpty())
    }

    @Test
    fun accountSwitchRejectsOldRefreshAndPublishesChange() {
        val pending = checkNotNull(store.loadSnapshot())
        val switched = original.copy(accountGeneration = 8L)
        other.saveCredentials(switched)
        assertFalse(store.rotateCredentials(pending, renewed))
        assertEquals(switched, backing.record)
        assertEquals(listOf(true to true), backing.events)
    }

    @Test
    fun logoutAndIdenticalReloginBothInvalidateOldRefresh() {
        val pending = checkNotNull(store.loadSnapshot())
        other.clearCredentials()
        assertFalse(store.rotateCredentials(pending, renewed))
        assertNull(backing.record)
        other.saveCredentials(original)
        assertFalse(store.rotateCredentials(pending, renewed))
        assertEquals(original, backing.record)
        assertEquals(listOf(true to false, true to true), backing.events)
    }

    @Test
    fun disableAndReenableCannotRevivePendingRefresh() {
        val pending = checkNotNull(store.loadSnapshot())
        other.setEnabled(false)
        assertFalse(store.rotateCredentials(pending, renewed))
        other.setEnabled(true)
        assertFalse(store.rotateCredentials(pending, renewed))
        assertEquals(original, backing.record)
        assertTrue(store.rotateCredentials(checkNotNull(store.loadSnapshot()), renewed))
        assertEquals(listOf(false to true, true to true), backing.events)
    }
}
