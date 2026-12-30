package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.connect.ConnectCluster
import com.weifurry.spotfurry.connect.ConnectView
import com.weifurry.spotfurry.data.spotify.LibraryAccounts
import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryPage
import com.weifurry.spotfurry.data.spotify.SpotifyLibraryQuery
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySource
import com.weifurry.spotfurry.playback.Access
import com.weifurry.spotfurry.playback.DeviceCheck
import com.weifurry.spotfurry.playback.PlaybackCoordinator
import com.weifurry.spotfurry.playback.RemoteDevice
import com.weifurry.spotfurry.playback.SpotifyTrackRouter
import com.weifurry.spotfurry.playback.WatchQueuePage
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.player.applyConnectView
import com.weifurry.spotfurry.presentation.player.blockedBy
import com.weifurry.spotfurry.presentation.player.desktopOwner
import com.weifurry.spotfurry.presentation.routes.ConnectLookup
import com.weifurry.spotfurry.presentation.routes.SongSelection
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class DesktopRemoteTest {
    private val local = LibraryBinding(LibraryOrigin.LOCAL, 7L)
    private val web = LibraryBinding(LibraryOrigin.WEB, 7L)
    private val song = SpotifyLibrarySong("a".repeat(22), "Test", "Artist", true)
    private val player = SpotfurryState.initial()
    private val accounts = LibraryAccounts(7, 7)
    private fun selection(owner: LibraryBinding?) = SongSelection(requireNotNull(WatchQueuePage.library(
        SpotifyLibraryQuery(SpotifyLibrarySource.LikedSongs, binding = owner),
        SpotifyLibraryPage(listOf(song), 1, null, binding = owner)
    ).select(0)), 7L)

    private fun view(controllable: Boolean): ConnectView {
        val cluster = ConnectCluster.parse(Json.parseToJsonElement("""{
            "active_device_id":"a","devices":{"a":{"name":"Speaker","capabilities":{"is_controllable":$controllable}}},
            "player_state":{"track":{"uri":"${song.remoteUri}","metadata":{"title":"Song"}},
            "duration":60000,"position":1500,"is_playing":true}}
        """).jsonObject)
        return ConnectView(local, "ok", cluster, 1000, (cluster.check as? DeviceCheck.Active)?.device)
    }

    @Test fun equalCountersNeverShareRemoteOrWritePermissions() {
        player.openSpotifyRemote(local, 1)
        assertFalse(player.remoteSelected(7, 1))
        assertFalse(player.remoteSelected(web, 1))
        player.applyConnectView(view(true), player.spotifyGeneration, 1, 3500)
        assertTrue(player.remoteSnapshotFor(local))
        assertFalse(player.remoteSnapshotFor(7))
        assertTrue(player.controlAllowed)
        assertEquals(4000f / 60000, player.progress, .0001f)
        player.reconcileRemote(8, 1, 7)
        assertTrue(player.remoteSelected(local, 1))
        player.reconcileRemote(7, 1, 8)
        assertFalse(player.isSpotifyPlayback)
        assertNull(player.remoteBinding)
        assertNull(player.remoteTarget)
    }

    @Test fun readOnlyTrackKeepsMetadataButCannotDispatchOrAdjustVolume() {
        player.openSpotifyRemote(local, 0)
        player.applyConnectView(view(false), player.spotifyGeneration, 0, 1000)
        assertTrue(player.remoteSnapshotFor(local))
        assertFalse(player.isSpotifyNotice)
        assertEquals("Song", player.currentTrack.title)
        assertNull(player.remoteTarget)
        assertNull(player.volumePercent)
        assertTrue(Tap.Volume(5).blockedBy(player))
        assertTrue(Tap.PlayPause.blockedBy(player))
        assertTrue(Tap.Next.blockedBy(player))
    }

    @Test fun staleViewCannotReplaceNewSelectionOrWatchEpoch() {
        player.openSpotifyRemote(local, 0)
        val old = player.spotifyGeneration
        player.openSpotifyRemote(local, 0)
        player.applyConnectView(view(true), old, 0, 1000)
        player.applyConnectView(view(true), player.spotifyGeneration, 1, 1000)
        assertTrue(player.isSpotifyNotice)
        player.openSpotifyRemote(web, 0)
        player.applyConnectView(view(true), player.spotifyGeneration, 0, 1000)
        assertTrue(player.remoteSelected(web, 0))
        assertFalse(player.controlAllowed)
        assertNull(player.desktopOwner(7, 0, true))
    }

    @Test fun subscriptionRequiresForegroundExplicitLocalSelectionAndMatchingEpoch() {
        assertNull(player.desktopOwner(7, 0, true))
        player.openSpotifyRemote(local, 0)
        assertEquals(local, player.desktopOwner(7, 0, true))
        assertNull(player.desktopOwner(7, 0, false))
        assertNull(player.desktopOwner(7, null, true))
        assertNull(player.desktopOwner(7, 1, true))
        assertNull(player.desktopOwner(null, 0, true))
        assertNull(player.desktopOwner(8, 0, true))
        player.returnToIdle()
        assertNull(player.desktopOwner(7, 0, true))
    }

    @Test fun remoteChoiceNeverRebindsLibraryRows() {
        val choice = selection(local)
        val request = requireNotNull(choice.remoteFor(accounts))
        assertEquals(local, request.binding)
        assertNull(request.queue)
        assertNotNull(choice.request.queue)
        assertNull(choice.remoteFor(LibraryAccounts(7, null)))
        assertNull(choice.remoteFor(LibraryAccounts(7, 8)))
        assertNull(selection(null).remoteFor(accounts))
        assertNull(selection(web).remoteFor(accounts))
        assertEquals(web, selection(web).remoteFor(LibraryAccounts(7, null))?.binding)
    }

    @Test fun chooserKeepsObservationDuringSendButRevokesReplacedGestures() = runBlocking {
        val choice = selection(local)
        val lookup = ConnectLookup(3)
        val device = RemoteDevice("a", "speaker")
        lookup.load({ true }) { Result.success(DeviceCheck.Active(device)) }
        assertTrue(lookup.targets(device))
        assertFalse(lookup.targets(RemoteDevice("a", "speaker")))
        choice.remote = lookup
        choice.sending = true
        assertTrue(choice.ownsLookup(lookup, 3))
        assertFalse(choice.ownsLookup(lookup, 4))
        assertFalse(choice.ownsLookup(lookup, null))
        choice.remote = ConnectLookup(3)
        assertFalse(choice.ownsLookup(lookup, 3))
    }

    @Test fun queuedSkipIsDroppedWhenADeviceWithTheSameIdReturnsOnANewConnection() = runBlocking {
        val commands = com.weifurry.spotfurry.presentation.player.RemoteCommandQueue()
        player.openSpotifyRemote(local, 0)
        player.applyConnectView(view(true), player.spotifyGeneration, 0, 1000)
        val first = player.remoteControlKey
        var calls = 0
        commands.submit(player, Tap.Next, send = {
            calls++
            commands.submit(player, Tap.Next, { error("should be queued") }, {}, { throw it })
            player.applyConnectView(view(true), player.spotifyGeneration, 0, 1001)
            Result.success(Unit)
        }, refresh = { error("do not refresh on the new device") }, failure = { throw it })
        assertNotSame(first, player.remoteControlKey)
        assertEquals(1, calls)
        assertFalse(commands.isBusy(player.spotifyGeneration))
    }

    @Test fun noWebLoginNeededForLocalSongAndRevisionCheckedAfterLookup() = runBlocking {
        var revision: Long? = 7L
        val router = SpotifyTrackRouter({ 7L }, { error("Web must not be consulted") }, PlaybackCoordinator(),
            localGeneration = { revision })
        val request = requireNotNull(selection(local).remoteFor(accounts))
        val device = RemoteDevice("a", "speaker")
        var sends = 0
        suspend fun play(change: Boolean) = router.requestRemote(request, device, { true }, {
            if (change) revision = 8L
            Result.success(DeviceCheck.Active(device))
        }) { uri, target, valid ->
            assertTrue(valid())
            assertEquals(song.remoteUri, uri)
            assertSame(device, target)
            sends++
            Result.success(Unit)
        }
        assertTrue(play(false).isSuccess)
        assertTrue(play(true).isFailure)
        assertEquals(1, sends)
        val webRouter = SpotifyTrackRouter({ 7L }, { Access.GRANTED }, PlaybackCoordinator())
        assertTrue(webRouter.requestRemote(request, device, { true }, { error("wrong route") }) { _, _, _ ->
            error("no Web fallback")
        }.isFailure)
    }
}
