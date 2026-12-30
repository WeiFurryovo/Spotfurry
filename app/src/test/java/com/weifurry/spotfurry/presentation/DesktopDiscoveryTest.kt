package com.weifurry.spotfurry.presentation

import com.weifurry.spotfurry.connect.ConnectCluster
import com.weifurry.spotfurry.connect.ConnectEvent
import com.weifurry.spotfurry.connect.ConnectLink
import com.weifurry.spotfurry.connect.ConnectObserver
import com.weifurry.spotfurry.connect.ConnectRequest
import com.weifurry.spotfurry.connect.ConnectRequests
import com.weifurry.spotfurry.connect.ConnectTiming
import com.weifurry.spotfurry.connect.ConnectTransport
import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.data.spotify.SpotifyApiException
import com.weifurry.spotfurry.playback.PlaybackCoordinator
import com.weifurry.spotfurry.playback.WatchPhase
import com.weifurry.spotfurry.playback.WatchSource
import com.weifurry.spotfurry.playback.WatchTrack
import com.weifurry.spotfurry.presentation.player.DesktopRemote
import com.weifurry.spotfurry.presentation.player.RemoteCommand
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.player.blockedBy
import com.weifurry.spotfurry.presentation.player.desktopOwner
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

/** Exercise the real observer and UI state machine with an in-memory Dealer, no account or audio. */
class DesktopDiscoveryTest {
    private val local = LibraryBinding(LibraryOrigin.LOCAL, 7L)
    private val web = LibraryBinding(LibraryOrigin.WEB, 7L)
    private val player = SpotfurryState.initial()
    private val desktop = DesktopRemote(player)
    private var revision: Long? = 7L
    private var epoch: Long? = 0L
    private var visible = true
    private var clock = 100L
    private fun current() = desktop.subscription(revision, epoch, visible)
    private val empty = ConnectCluster.parse(Json.parseToJsonElement("""{"devices":{}}""").jsonObject)
    private fun song(
        device: String = "phone", name: String = "A", control: Boolean = true,
        paused: Boolean = false, buffering: Boolean = false, playing: Boolean = true
    ) = ConnectCluster.parse(Json.parseToJsonElement("""{
        "active_device_id":"$device","devices":{"$device":{"name":"Phone","volume":32768,
        "capabilities":{"is_controllable":$control,"volume_steps":20}}},
        "player_state":{"is_playing":$playing,"is_paused":$paused,"is_buffering":$buffering,
        "duration":60000,"position":1250,"track":{"uri":"spotify:track:${name.repeat(22)}",
        "metadata":{"title":"Song $name","artist_name":"Artist","image_url":"spotify:image:${"a".repeat(40)}"}},
        "next_tracks":[{"uri":"spotify:track:${"b".repeat(22)}"}]}}
    """).jsonObject)

    private class Link(val initial: ConnectCluster) : ConnectLink {
        override val events = Channel<ConnectEvent>(16).apply { trySend(ConnectEvent.Hello("test")) }
        var register: suspend () -> ConnectCluster = { initial }
        val requests = mutableListOf<ConnectRequest>()
        var closed = false
        override fun pulse(reply: Boolean) = true
        override suspend fun exchange(id: String, request: ConnectRequest, current: () -> Boolean): ConnectCluster? {
            assertTrue(current())
            requests += request
            if (requests.size == 1) return register()
            return null
        }
        override fun close(id: String?, observer: String) {
            assertFalse(closed)
            assertEquals(ConnectRequests.unregister(observer).path, requests.first().path)
            closed = true
        }
        suspend fun push(cluster: ConnectCluster) {
            events.trySend(ConnectEvent.Update(cluster)).getOrThrow()
            yield()
        }
        fun assertPassive() {
            assertEquals("PUT", requests.single().method)
            assertTrue(requests.single().path.contains("/devices/hobs_"))
        }
    }

    private val links = ArrayDeque<Link>()
    private val observer = ConnectObserver(ConnectTransport { owner, _, valid ->
        assertTrue(valid())
        assertEquals(LibraryBinding(LibraryOrigin.LOCAL, requireNotNull(revision)), owner)
        links.removeFirst()
    }, ConnectTiming(backoffMs = emptyList()), { clock })

    private fun CoroutineScope.start(link: Link) = launch(start = CoroutineStart.UNDISPATCHED) {
        links.addLast(link)
        desktop.observe(observer, requireNotNull(current()), ::current) { clock }
    }

    private fun assertIdle() {
        assertTrue(player.queue.isEmpty())
        assertFalse(player.isSpotifyPlayback || player.isPlaying || player.controlAllowed || player.hasProgress)
        assertNull(player.remoteBinding)
        assertNull(player.remoteTarget)
        assertNull(player.volumePercent)
        assertNull(desktop.view)
    }

    @Test fun onlyVisibleIdleDesktopCanDiscoverAndEveryWatchPhaseTakesPrecedence() {
        assertEquals(local, current()!!.owner)
        assertNull(current()!!.manualGeneration)
        assertNull(desktop.subscription(7, 0, false))
        assertNull(desktop.subscription(null, 0, true))
        assertNull(player.desktopOwner(7, 0, true)) // An empty queue isn't a remote queue.
        val hub = PlaybackCoordinator()
        val watch = hub.Publisher(WatchSource.DOCUMENT, { error("stop") }, { error("pause") })
        val original = current()
        for (phase in WatchPhase.entries) {
            watch.update(WatchTrack(phase, "Local", "Test", 0, 1000))
            assertNull(desktop.subscription(7, hub.remoteEpoch, true))
        }
        watch.close()
        assertNotEquals(original, desktop.subscription(7, hub.remoteEpoch, true))
        player.loadPlaylist(player.playlists.first())
        assertNull(current())
        player.togglePlayPause()
        assertNull(current())
        desktop.exit(player.spotifyGeneration)
        assertNotNull(current())
    }

    @Test fun alreadyPlayingOnOpenShowsArtworkProgressAndQueueWithoutACommand() = runBlocking {
        val link = Link(song())
        val idle = current()
        val job = start(link)
        assertTrue(player.remoteSnapshotFor(local) && player.isPlaying && player.controlAllowed)
        assertFalse(player.remoteSelected(web, epoch))
        assertEquals("Song A", player.currentTrack.title)
        assertEquals("Artist", player.currentTrack.artist)
        assertEquals("https://i.scdn.co/image/" + "a".repeat(40), player.currentTrack.coverUrl)
        assertEquals(1250f / 60000, player.progress, .0001f)
        assertEquals(50, player.volumePercent)
        assertEquals(1, desktop.view!!.cluster!!.upcoming.size)
        assertEquals("empty", player.saveSelection())
        assertEquals(local, player.desktopOwner(revision, epoch, true))
        assertEquals(idle, current())
        clock += 2000
        withTimeout(4000) { while (player.progress < .05f) delay(10) }
        assertEquals(3250f / 60000, player.progress, .0001f)
        job.cancelAndJoin()
        assertTrue(link.closed)
        link.assertPassive()
        assertIdle()
    }

    @Test fun emptyHistoryAndBufferingStaySilentThenLivePushUsesTheOriginalSubscription() = runBlocking {
        val request = current()
        val link = Link(empty)
        val job = start(link)
        assertIdle()
        link.push(song(paused = true))
        assertIdle()
        link.push(song(buffering = true))
        assertIdle()
        assertEquals(0, player.spotifyGeneration)
        link.push(song())
        val target = player.remoteTarget
        assertNotNull(target)
        val generation = player.spotifyGeneration
        link.push(song(paused = true))
        assertFalse(player.isPlaying)
        assertFalse(Tap.PlayPause.blockedBy(player))
        assertSame(target, player.remoteTarget)
        link.push(song())
        assertTrue(player.isPlaying)
        link.push(song(name = "B"))
        assertEquals("Song B", player.currentTrack.title)
        assertEquals(generation, player.spotifyGeneration)
        link.push(empty)
        assertIdle()
        assertEquals(request, current())
        link.push(song(device = "other"))
        assertEquals("other", player.remoteTarget?.id)
        assertNotEquals(generation, player.spotifyGeneration)
        assertEquals(request, current())
        assertFalse(link.closed)
        job.cancelAndJoin()
        link.assertPassive()
    }

    @Test fun onlyAnExplicitPauseOnTheSameDeviceAndTrackRetainsTheSong() = runBlocking {
        val link = Link(song())
        val job = start(link)
        for (other in listOf(song(device = "second", paused = true), song(name = "B", paused = true),
            song(playing = false), song(buffering = true))) {
            link.push(other)
            assertIdle()
            link.push(song())
            assertTrue(player.isPlaying)
        }
        job.cancelAndJoin()
        link.assertPassive()
    }

    @Test fun readOnlyDiscoveryHasNoCommandTargetOrVolumeFallback() = runBlocking {
        val link = Link(song(control = false))
        val job = start(link)
        assertTrue(player.remoteSnapshotFor(local) && player.isPlaying)
        assertNull(player.remoteTarget)
        assertNull(player.volumePercent)
        assertTrue(Tap.Volume(5).blockedBy(player) && Tap.PlayPause.blockedBy(player))
        job.cancelAndJoin()
        link.assertPassive()
    }

    @Test fun exitingWhilePlayingSilencesFurtherPushesUntilNextForegroundButNotManualEntry() = runBlocking {
        val link = Link(song())
        val job = start(link)
        desktop.exit(player.spotifyGeneration)
        assertIdle()
        assertNull(current())
        link.push(song())
        withTimeout(2000) { job.join() }
        assertIdle()
        assertTrue(link.closed)
        link.assertPassive()
        visible = false
        visible = true
        assertNull(current())
        player.openSpotifyRemote(local, 0)
        assertEquals(player.spotifyGeneration, current()!!.manualGeneration)
        val manual = Link(song(paused = true))
        val manualJob = start(manual)
        assertTrue(player.remoteSnapshotFor(local) && !player.isPlaying)
        desktop.exit(player.spotifyGeneration)
        manualJob.cancelAndJoin()
        assertNull(current())
        desktop.onForeground()
        assertNotNull(current())
    }

    @Test fun aDisconnectIsSilentEvenIfItBeatsTheExitGesture() = runBlocking {
        val link = Link(song())
        val job = start(link)
        val selection = player.spotifyGeneration
        link.events.close(IOException())
        withTimeout(2000) { job.join() }
        assertIdle()
        assertNotNull(current())
        desktop.exit(selection)
        assertNull(current())
        link.assertPassive()
    }

    @Test fun errorsAreHiddenOnlyDuringDiscoveryAndManualEntryStillShowsStatus() = runBlocking {
        for (manual in listOf(false, true)) {
            if (manual) player.openSpotifyRemote(local, 0)
            val link = Link(empty).apply { register = { throw SpotifyApiException(403) } }
            start(link).join()
            if (manual) assertTrue(player.isSpotifyNotice && !player.controlAllowed) else assertIdle()
            assertTrue(link.closed)
            link.assertPassive()
        }
    }

    @Test fun watchAccountVisibilityAndExplicitChoiceInvalidateDelayedRegistration() = runBlocking {
        val gate = CompletableDeferred<ConnectCluster>()
        val link = Link(empty).apply { register = { gate.await() } }
        val job = start(link)
        assertIdle()
        player.openSpotifyRemote(web, 0)
        assertNull(current())
        gate.complete(song())
        withTimeout(2000) { job.join() }
        assertTrue(player.remoteSelected(web, epoch) && player.isSpotifyNotice)
        assertTrue(link.closed)
        link.assertPassive()
        player.returnToIdle()
        for (invalidate in listOf<() -> Unit>({ epoch = null }, { epoch = 2L }, { revision = 8L },
            { revision = null }, { visible = false })) {
            revision = 7L
            epoch = 0L
            visible = true
            val late = Link(empty).apply { register = { invalidate(); song() } }
            start(late).join()
            assertIdle()
            assertTrue(late.closed)
            late.assertPassive()
        }
    }

    @Test fun staleDismissAndCleanupCannotEraseNewWebManualOrPreviewSelections() = runBlocking {
        for (owner in listOf(web, local, null)) {
            val link = Link(song())
            val job = start(link)
            val old = player.spotifyGeneration
            if (owner == null) player.loadPlaylist(player.playlists.first()) else player.openSpotifyRemote(owner, 0)
            desktop.exit(old)
            link.push(song(name = "B"))
            withTimeout(2000) { job.join() }
            if (owner != null) assertTrue(player.remoteSelected(owner, epoch) && player.isSpotifyNotice)
            else assertEquals(player.playlists.first().tracks, player.queue)
            assertNull(desktop.view)
            link.assertPassive()
            player.returnToIdle()
        }
    }

    @Test fun sleepingDropsControlsAndResumeRequiresAFreshLiveSnapshot() = runBlocking {
        val first = Link(song())
        val job = start(first)
        val target = requireNotNull(player.remoteTarget)
        visible = false
        assertNull(current())
        assertTrue(observer.command(local, target, RemoteCommand.Next) { true }.isFailure)
        job.cancelAndJoin()
        assertTrue(first.closed)
        assertIdle()
        epoch = 6L // A watch session may have started and ended while the activity was stopped.
        visible = true
        desktop.onForeground()
        val next = Link(song(paused = true))
        val resumed = start(next)
        assertIdle()
        next.push(song())
        assertTrue(player.remoteSelected(local, 6L))
        assertNotSame(target, player.remoteTarget)
        assertTrue(observer.command(local, target, RemoteCommand.Next) { true }.isFailure)
        resumed.cancelAndJoin()
        first.assertPassive()
        next.assertPassive()
    }
}
