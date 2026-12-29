package com.weifurry.spotfurry.playback

import com.weifurry.spotfurry.data.spotify.CONTROL_PLAYBACK
import com.weifurry.spotfurry.data.spotify.READ_PLAYBACK
import com.weifurry.spotfurry.data.spotify.Denial
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.connectDeviceHint
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.player.blockedBy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SourceReadinessTest {
    private val client = SpotifyPlaybackClient()
    private val permissions = setOf(CONTROL_PLAYBACK, READ_PLAYBACK)
    private val device = RemoteDevice("first", "Living room")
    private val ready = DeviceCheck.Active(device)
    private fun decode(list: String) = client.decodeDevices("""{"devices":[$list]}""")
    private val active = """{"name":"Living room","id":"first","is_active":true,"is_restricted":false}"""

    @Test fun accountIsNotADevice() {
        assertEquals(Access.SIGN_IN, playbackAccess(false, permissions))
        assertEquals(Access.UNKNOWN, playbackAccess(true, null))
        assertEquals(Access.AUTHORIZE, playbackAccess(true, setOf(READ_PLAYBACK)))
        assertEquals(Access.AUTHORIZE, playbackAccess(true, setOf(CONTROL_PLAYBACK)))
        assertEquals(Access.GRANTED, playbackAccess(true, permissions))
        assertEquals(Readiness.NO_DEVICE, readiness(Access.GRANTED, false, true, DeviceCheck.Inactive))
    }

    @Test fun choosingASongDoesNotRequestConnectOrRequireItsLogin() {
        for (access in Access.entries) {
            assertEquals(Readiness.ON_DEMAND, readiness(access, false, true, null))
        }
        assertEquals(Readiness.SIGN_IN, readiness(Access.SIGN_IN, false, true, DeviceCheck.Checking))
        assertEquals(Readiness.AUTHORIZE, readiness(Access.AUTHORIZE, false, true, DeviceCheck.Checking))
        assertEquals(Readiness.CHECKING, readiness(Access.GRANTED, false, true, DeviceCheck.Checking))
        assertEquals(Readiness.BUSY, readiness(Access.GRANTED, true, true, DeviceCheck.Checking))
        assertEquals(Readiness.UNAVAILABLE, readiness(Access.GRANTED, false, false, null))
    }

    @Test fun everyGateMustBeOpenEvenAfterSuccessfulDeviceDiscovery() {
        val statuses = listOf(null, ready, DeviceCheck.Inactive, DeviceCheck.Unconfirmed, DeviceCheck.Restricted,
            DeviceCheck.Checking, DeviceCheck.Failed("Offline"))
        for (access in Access.entries) for (check in statuses) for (local in listOf(false, true)) {
            for (playable in listOf(false, true)) {
                val allowed = readiness(access, local, playable, check) == Readiness.READY
                assertEquals(access == Access.GRANTED && check === ready && !local && playable, allowed)
            }
        }
    }

    @Test fun deviceDenialIsNotLabeledAsFailureOfWatchPlayback() {
        val hint = SpotifyApiException(403).connectDeviceHint()
        assertTrue(hint.contains("设备列表"))
        assertTrue(hint.contains("403"))
        assertFalse(hint.contains("Premium"))
        val status = readiness(Access.GRANTED, false, true, DeviceCheck.Failed(hint))
        assertTrue(status.label.contains("遥控"))
        assertTrue(SpotifyApiException(403, Denial.SCOPE).connectDeviceHint().contains("授权"))
        assertTrue(SpotifyApiException(429).connectDeviceHint().contains("请求过多"))
    }

    @Test fun inactiveOrMissingDeviceNeverPasses() {
        assertEquals(DeviceCheck.Inactive, decode(""))
        assertEquals(DeviceCheck.Inactive, decode("""{"id":"first","is_active":false}"""))
        assertEquals(DeviceCheck.Unconfirmed, decode("""{"is_active":true,"is_restricted":false,"id":null}"""))
        assertEquals(DeviceCheck.Unconfirmed, decode("""{"is_active":true,"id":"first"}"""))
        assertEquals(DeviceCheck.Unconfirmed, decode("$active,$active"))
        assertEquals(DeviceCheck.Restricted, decode("""{"is_active":true,"is_restricted":true}"""))
    }

    @Test fun activeDeviceIsConfirmedByIdNotDisplayName() {
        assertTrue(sameDestination(device, decode(active)))
        assertFalse(sameDestination(device, decode(active.replace("first", "second"))))
        assertFalse(sameDestination(device, DeviceCheck.Failed("error")))
        assertFalse(sameDestination(device, DeviceCheck.Restricted))
        assertFalse(sameDestination(device, DeviceCheck.Inactive))
        assertFalse(device.toString().contains(device.id))
    }

    @Test fun commandsAreScopedToTheSelectedDestination() {
        val target = RemoteDevice("test&a=b", "test")
        assertEquals("/action?device_id=test%26a%3Db", client.devicePath("/action", target))
        assertEquals("/action?state=true&device_id=test%26a%3Db", client.devicePath("/action?state=true", target))
    }

    @Test fun statusCanBeDisplayedWithoutADestination() {
        fun read(deviceJson: String) = client.decodePlayback("""{"item":{"name":"Test"},"device":$deviceJson}""")!!
        assertEquals(device.id, read(active).target?.id)
        assertNull(read("null").target)
        assertNull(read("""{"is_active":false,"is_restricted":false,"id":"first"}""").target)
        assertNull(read("""{"is_active":true,"is_restricted":true,"id":"first"}""").target)
    }

    @Test fun readOnlyDisablesTransportAtBothUiAndQueue() = runBlocking {
        val state = SpotfurryState.initial(true)
        state.syncSpotifyPlayback(Track("one", "Test", "", 9), .1f, true, false, RepeatMode.Off,
            null, "Device", controlAllowed = false, target = device)
        assertTrue(state.isPlaying)
        assertNull(state.remoteTarget)
        assertTrue(state.playbackLabel.contains("只读"))
        val queue = RemoteCommandQueue()
        for (tap in listOf(Tap.Next, Tap.Previous, Tap.PlayPause, Tap.Shuffle, Tap.Repeat, Tap.Volume(5))) {
            assertTrue(tap.blockedBy(state))
            queue.submit(state, tap, { error("read-only command was sent") }, {}, { throw it })
        }
    }

    @Test fun noRemoteIdentitySurvivesSourceOrAccountChange() {
        val state = SpotfurryState.initial(true)
        fun sync() = state.syncSpotifyPlayback(Track("id", "Title", "Artist", 10), .2f, true,
            false, RepeatMode.Off, 10, device.name, target = device)
        sync()
        assertSame(device, state.remoteTarget)
        assertEquals("remote", state.saveSelection())
        state.disconnectSpotify("exit")
        assertNull(state.remoteTarget)
        sync()
        state.loadPlaylist(state.playlists.first())
        assertNull(state.remoteTarget)
        assertFalse(Tap.PlayPause.blockedBy(state))
    }
}
