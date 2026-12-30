package com.weifurry.spotfurry.presentation.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.weifurry.spotfurry.connect.ConnectObserver
import com.weifurry.spotfurry.connect.ConnectView
import com.weifurry.spotfurry.connect.connectClockMs
import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.playplay.PlayPlayStateBus
import com.weifurry.spotfurry.playplay.libraryRevision
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal fun SpotfurryState.desktopOwner(revision: Long?, epoch: Long?, visible: Boolean): LibraryBinding? =
    remoteBinding?.takeIf {
        visible && shouldPollSpotify && it.origin == LibraryOrigin.LOCAL && it.generation == revision &&
            remoteSelected(it, epoch)
    }

/** The discovery socket must outlive a transition from idle to playing and back. An explicit
 * selection, in contrast, belongs to exactly one player generation. */
internal data class DesktopSubscription(val owner: LibraryBinding, val epoch: Long, val manualGeneration: Int?)

/** Main-thread only. Discovery publishes no device, track, control or error until a device is
 * actually playing. It never issues a playback command or changes the watch's audio output. */
internal class DesktopRemote(private val player: SpotfurryState) {
    var view by mutableStateOf<ConnectView?>(null)
        private set
    private var discoveredGeneration by mutableStateOf<Int?>(null)
    private val following get() = discoveredGeneration == player.spotifyGeneration
    private var dismissed by mutableStateOf(false)
    private var run: Job? = null

    fun exit(selection: Int) {
        // A disconnect can just have cleared the song. Honour the exit in that case too,
        // but don't let a delayed click dismiss a newer Web, Desktop or demo selection.
        if (player.queue.isEmpty()) {
            dismissed = true
            return
        }
        if (selection != player.spotifyGeneration) return
        if (player.isSpotifyPlayback) dismissed = true
        discoveredGeneration = null
        view = null
        player.returnToIdle()
    }

    fun onForeground() { dismissed = false }

    fun subscription(revision: Long?, epoch: Long?, visible: Boolean): DesktopSubscription? {
        if (!visible || revision == null || epoch == null) return null
        if (player.isSpotifyPlayback) {
            val owner = player.desktopOwner(revision, epoch, visible) ?: return null
            return DesktopSubscription(owner, epoch, player.spotifyGeneration.takeUnless { following })
        }
        if (dismissed || player.queue.isNotEmpty()) return null
        return DesktopSubscription(LibraryBinding(LibraryOrigin.LOCAL, revision), epoch, null)
    }

    private fun clearDiscovery() {
        if (following) player.returnToIdle()
        discoveredGeneration = null
        view = null
    }

    private fun display(request: DesktopSubscription, update: ConnectView, now: Long) {
        if (request.manualGeneration == null) {
            val playback = update.cluster?.playback
            val device = update.cluster?.devices?.firstOrNull { it.active }
            val previous = view?.cluster?.devices?.firstOrNull { it.active }
            // A stale paused song must not take over on launch. After following a live song,
            // retain its controls on pause so the user can resume it on that same device.
            val retained = following && update.cluster?.explicitlyPaused == true && device != null &&
                device.id == previous?.id && playback?.id == player.currentTrackId
            if (device == null || playback == null || (!playback.isPlaying && !retained)) {
                clearDiscovery()
                return
            }
            if (!following) {
                player.openSpotifyRemote(request.owner, request.epoch)
                discoveredGeneration = player.spotifyGeneration
            }
        }
        view = update
        player.applyConnectView(update, player.spotifyGeneration, request.epoch, now)
    }

    suspend fun observe(
        observer: ConnectObserver, request: DesktopSubscription, current: () -> DesktopSubscription?,
        now: () -> Long = ::connectClockMs
    ) = coroutineScope {
        val job = checkNotNull(coroutineContext[Job])
        if (!isActive || current() != request) return@coroutineScope
        run = job
        // Advance this guard only for changes made by our own synchronous publication.
        var expected = player.spotifyGeneration
        fun valid() = isActive && run === job && expected == player.spotifyGeneration && current() == request
        var ticker: Job? = null
        try {
            observer.observe(request.owner, ::valid) push@{ update ->
                if (!valid() || update.owner != request.owner) return@push
                ticker?.cancel()
                display(request, update, now())
                expected = player.spotifyGeneration
                if (view === update && player.isPlaying && player.hasProgress) {
                    val generation = player.spotifyGeneration
                    ticker = launch {
                        while (valid() && player.progress < 1f) {
                            delay(1_000)
                            if (view !== update || !valid()) break
                            player.applyConnectView(update, generation, request.epoch, now())
                        }
                    }
                }
            }
        } finally {
            ticker?.cancel()
            if (run === job) {
                run = null
                if (request.manualGeneration == null) {
                    clearDiscovery()
                } else if (view?.cluster != null) {
                    // Keep explicit errors visible, but never keep a stale controllable snapshot.
                    view = null
                    if (player.acceptsSpotifyResult(request.manualGeneration) && player.remoteBinding == request.owner) {
                        player.showSpotifyPlaybackNotice("遥控已断开", "返回播放器时重新连接")
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberDesktopRemote(
    state: SpotfurryState, observer: ConnectObserver, revision: Long?, visible: Boolean, showing: () -> Boolean
): DesktopRemote {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestShowing by rememberUpdatedState(showing)
    val remote = remember(state) { DesktopRemote(state) }
    LifecycleEventEffect(Lifecycle.Event.ON_START) { remote.onForeground() }
    val latestRevision by rememberUpdatedState(revision)
    val latestVisible by rememberUpdatedState(visible)
    LaunchedEffect(lifecycle, remote, observer) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // Re-read the watch epoch on every resume, even if a whole local session started
            // and ended in the background. Equal requests keep their socket across pushes.
            snapshotFlow { remote.subscription(latestRevision, watchPlayback.remoteEpoch, latestVisible) }
                .collectLatest { request ->
                    if (request == null) return@collectLatest
                    remote.observe(observer, request, current = {
                        remote.subscription(PlayPlayStateBus.flow.value.libraryRevision,
                            watchPlayback.remoteEpoch, latestShowing())
                    })
                }
        }
    }
    return remote
}
