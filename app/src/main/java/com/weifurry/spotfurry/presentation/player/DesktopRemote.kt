package com.weifurry.spotfurry.presentation.player

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal fun SpotfurryState.desktopOwner(revision: Long?, epoch: Long?, visible: Boolean): LibraryBinding? =
    remoteBinding?.takeIf {
        visible && shouldPollSpotify && it.origin == LibraryOrigin.LOCAL && it.generation == revision &&
            remoteSelected(it, epoch)
    }

/** A single subscription spans the player and its queue. Neither an account nor a restored
 * navigation entry alone starts a socket. Progress ticks are entirely local. */
@Composable
internal fun rememberDesktopRemote(
    state: SpotfurryState, observer: ConnectObserver, revision: Long?, visible: Boolean, showing: () -> Boolean
): State<ConnectView?> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val latestShowing by rememberUpdatedState(showing)
    val view = remember(state) { mutableStateOf<ConnectView?>(null) }
    val generation = state.spotifyGeneration
    val owner = state.desktopOwner(revision, watchPlayback.remoteEpoch, visible)
    LaunchedEffect(lifecycle, generation, observer, owner) {
        if (owner == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            fun valid() = state.acceptsSpotifyResult(generation) && latestShowing() &&
                state.desktopOwner(PlayPlayStateBus.flow.value.libraryRevision, watchPlayback.remoteEpoch, true) == owner
            var last: ConnectView? = null
            var ticker: Job? = null
            try {
                observer.observe(owner, ::valid) { update ->
                    if (!valid()) return@observe
                    last = update
                    view.value = update
                    state.applyConnectView(update, generation, watchPlayback.remoteEpoch, connectClockMs())
                    ticker?.cancel()
                    if (state.isPlaying && state.hasProgress) ticker = launch {
                        while (valid() && state.progress < 1f) {
                            delay(1_000)
                            if (view.value !== update || !valid()) break
                            state.applyConnectView(update, generation, watchPlayback.remoteEpoch, connectClockMs())
                        }
                    }
                }
            } finally {
                ticker?.cancel()
                // Keep a final error visible until exit, not a stale controllable snapshot.
                if (last != null && view.value === last && last?.cluster != null) {
                    view.value = null
                    if (state.acceptsSpotifyResult(generation) && state.remoteBinding == owner) {
                        state.showSpotifyPlaybackNotice("遥控已断开", "返回播放器时重新连接")
                    }
                }
            }
        }
    }
    return view
}
