package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SpotifyTrackRouterTest {
    private var account = 4L
    private var access = Access.GRANTED
    private val hub = PlaybackCoordinator()
    private val track = SpotifyLibrarySong("X".repeat(22), "Fixture", "", true)
    private val selection = SpotifySelection(track, account)
    private val target = RemoteDevice("one", "Watch")
    private var permitted = true
    private var response: WatchStartResult = WatchStartResult.Headphones
    private var onConnect: suspend () -> Unit = {}
    private val starts = mutableListOf<String>()
    private val sdk = object : AuthorizedSpotifyPlayer {
        override fun canStart(trackId: String, account: Long) = permitted && trackId == track.id && account == selection.account
        override suspend fun requestStart(trackId: String, account: Long, current: () -> Boolean): WatchStartResult {
            assertEquals(selection.account, account)
            onConnect()
            if (!current()) return WatchStartResult.Changed
            starts += trackId
            return response
        }
    }
    private val router = SpotifyTrackRouter({ account }, { access }, hub, sdk)

    @Test fun missingProviderCannotStartEvenWithAllRemotePermissions() = runBlocking {
        val app = SpotifyTrackRouter({ account }, { access }, hub)
        assertEquals(SpotifyWatchAccess.NO_PROVIDER, app.watchAccess(selection))
        assertEquals(WatchStartResult.Rejected, app.requestOnWatch(selection) { true })
        assertNull(hub.active.value)
    }

    @Test fun signedOutAndUnavailableAreNotPlayable() = runBlocking {
        access = Access.SIGN_IN
        assertEquals(SpotifyWatchAccess.SIGNED_OUT, router.watchAccess(selection))
        assertEquals(WatchStartResult.Rejected, router.requestOnWatch(selection) { true })
        access = Access.GRANTED
        val unavailable = SpotifySelection(track.copy(playable = false), account)
        assertEquals(SpotifyWatchAccess.UNAVAILABLE, router.watchAccess(unavailable))
        assertEquals(WatchStartResult.Rejected, router.requestOnWatch(unavailable) { true })
        assertTrue(starts.isEmpty())
    }

    @Test fun watchDoesNotRequireAConnectTargetAndAcceptanceIsNotPlayback() = runBlocking {
        access = Access.AUTHORIZE // signed in, not granted Connect control
        assertEquals(SpotifyWatchAccess.READY, router.watchAccess(selection))
        assertTrue(starts.isEmpty())
        assertEquals(WatchStartResult.Headphones, router.requestOnWatch(selection) { true })
        assertEquals(listOf(track.id), starts)
        assertNull(hub.active.value)
    }

    @Test fun rechecksGrantAndSelectionBeforeStarting() = runBlocking {
        assertEquals(SpotifyWatchAccess.READY, router.watchAccess(selection))
        permitted = false
        assertEquals(WatchStartResult.Rejected, router.requestOnWatch(selection) { true })
        permitted = true
        assertEquals(WatchStartResult.Changed, router.requestOnWatch(selection) { false })
        account++
        assertEquals(WatchStartResult.Changed, router.requestOnWatch(selection) { true })
        assertTrue(starts.isEmpty())
    }

    @Test fun existingPlaybackIsNotReplacedAndARejectedTapDoesNotChangeSource() = runBlocking {
        val owner = hub.Publisher(WatchSource.DOCUMENT, { fail("unexpected stop") }, {})
        owner.update(WatchTrack(WatchPhase.PAUSED, "", "", 0, 0))
        assertEquals(SpotifyWatchAccess.BUSY, router.watchAccess(selection))
        assertEquals(WatchStartResult.Busy, router.requestOnWatch(selection) { true })
        assertEquals(WatchSource.DOCUMENT, hub.active.value?.source)
        owner.close()
        response = WatchStartResult.Rejected
        assertEquals(WatchStartResult.Rejected, router.requestOnWatch(selection) { true })
        assertEquals(listOf(track.id), starts)
        assertNull(hub.active.value)
    }

    @Test fun dispatchRechecksAccountSelectionPermissionAndEpochAfterConnection() = runBlocking {
        var selected = true
        onConnect = { selected = false }
        assertEquals(WatchStartResult.Changed, router.requestOnWatch(selection) { selected })
        onConnect = { permitted = false }
        assertEquals(WatchStartResult.Changed, router.requestOnWatch(selection) { true })
        permitted = true
        onConnect = {
            val owner = hub.Publisher(WatchSource.DOCUMENT, {}, {})
            owner.update(WatchTrack(WatchPhase.WAITING, "", "", 0, 0))
            owner.close()
        }
        assertEquals(WatchStartResult.Changed, router.requestOnWatch(selection) { true })
        onConnect = { account++ }
        assertEquals(WatchStartResult.Changed, router.requestOnWatch(selection) { true })
        assertTrue(starts.isEmpty())
    }

    @Test fun duplicateAndRemoteTapsAreFencedUntilTheLocalRequestFinishes() = runBlocking {
        onConnect = {
            assertEquals(WatchStartResult.Busy, router.requestOnWatch(selection) { true })
            val other = router.requestRemote(selection, target, { true }, { error("unexpected check") }) { _, _, _ ->
                error("unexpected transfer")
            }
            assertTrue(other.isFailure)
        }
        assertEquals(WatchStartResult.Headphones, router.requestOnWatch(selection) { true })
        assertEquals(listOf(track.id), starts)
        onConnect = { error("connection failed") }
        assertEquals(WatchStartResult.Disconnected, router.requestOnWatch(selection) { true })
        onConnect = {}
        assertEquals(WatchStartResult.Headphones, router.requestOnWatch(selection) { true })
        assertEquals(2, starts.size)
    }

    @Test fun cancellingAWatchConnectionReleasesTheTapGuardWithoutSending() = runBlocking {
        onConnect = { throw CancellationException() }
        try {
            router.requestOnWatch(selection) { true }
            fail("cancellation swallowed")
        } catch (_: CancellationException) {
            assertTrue(starts.isEmpty())
        }
        onConnect = {}
        assertEquals(WatchStartResult.Headphones, router.requestOnWatch(selection) { true })
        assertEquals(listOf(track.id), starts)
    }

    @Test fun anOldAccountsConnectionFailureCannotSurfaceAsTheCurrentUsersError() = runBlocking {
        onConnect = { account++; error("old account") }
        assertEquals(WatchStartResult.Changed, router.requestOnWatch(selection) { true })
        assertTrue(starts.isEmpty())
    }

    @Test fun remoteTapNeverCallsLocalPlayerEvenWhenDeviceNamedWatch() = runBlocking {
        var calls = 0
        val result = router.requestRemote(selection, target, { true }, { Result.success(DeviceCheck.Active(target)) }) { uri, device, valid ->
            assertTrue(valid())
            assertEquals(track.remoteUri, uri)
            assertSame(target, device)
            calls++
            Result.success(Unit)
        }
        assertTrue(result.isSuccess)
        assertEquals(1, calls)
        assertNull(hub.active.value)
        assertTrue(starts.isEmpty())
    }

    @Test fun activeDeviceReplacementIsNotASilentTransfer() = runBlocking {
        val fresh = DeviceCheck.Active(RemoteDevice("another", target.name))
        val result = router.requestRemote(selection, target, { true }, { Result.success(fresh) }) { _, _, _ -> error("wrong device") }
        assertEquals("DEVICE_CHANGED", (result.exceptionOrNull() as SpotifySessionException).reason)
        assertTrue(starts.isEmpty())
    }

    @Test fun accountChangeDuringDeviceLookupBlocksTheCommand() = runBlocking {
        val result = router.requestRemote(selection, target, { true }, {
            account++
            Result.success(DeviceCheck.Active(target))
        }) { _, _, _ -> error("wrong account") }
        assertEquals("CHANGED", (result.exceptionOrNull() as SpotifySessionException).reason)
        assertTrue(starts.isEmpty())
    }

    @Test fun remoteCheckCannotOutliveALocalSessionOrPermissionChange() = runBlocking {
        val result = router.requestRemote(selection, target, { true }, {
            val owner = hub.Publisher(WatchSource.ONLINE, {}, {})
            owner.update(WatchTrack(WatchPhase.WAITING, "", "", 0, 0))
            owner.close()
            Result.success(DeviceCheck.Active(target))
        }) { _, _, _ -> error("stale command") }
        assertTrue(result.isFailure)
        val expired = router.requestRemote(selection, target, { true }, { Result.success(DeviceCheck.Active(target)) }) { _, _, valid ->
            access = Access.UNKNOWN
            assertFalse(valid())
            Result.failure(SpotifySessionException("CHANGED"))
        }
        assertTrue(expired.isFailure)
    }

    @Test fun standalonePlayerCanStartWithoutWebSession() = runBlocking {
        access = Access.SIGN_IN
        val standalone = object : AuthorizedSpotifyPlayer by sdk {
            override val requiresWebSession: Boolean = false
        }
        response = WatchStartResult.Playing
        val standaloneRouter = SpotifyTrackRouter({ account }, { access }, hub, standalone)
        assertEquals(SpotifyWatchAccess.READY, standaloneRouter.watchAccess(selection))
        assertEquals(WatchStartResult.Playing, standaloneRouter.requestOnWatch(selection) { true })
        assertEquals(listOf(track.id), starts)
    }

    @Test fun cancellationDoesNotFallbackToAnotherPlayer() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                router.requestRemote(selection, target, { true }, { throw CancellationException() }) { _, _, _ -> error("sent") }
            }
        }
        assertTrue(starts.isEmpty())
    }
}
