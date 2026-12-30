package com.weifurry.spotfurry.presentation.routes

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.weifurry.spotfurry.data.spotify.READ_PLAYBACK
import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.data.spotify.SpotifyPlaybackClient
import com.weifurry.spotfurry.data.spotify.SpotifySession
import com.weifurry.spotfurry.data.spotify.SpotifySessionException
import com.weifurry.spotfurry.data.spotify.spotifyHint
import com.weifurry.spotfurry.playback.watchPlayback
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class QueueData(val rows: List<SpotifyLibrarySong>? = null, val message: String? = null)

/** Read only when the queue is visible. A remote snapshot is never a watch playlist. */
@Composable
internal fun rememberUpcoming(
    session: SpotifySession,
    api: SpotifyPlaybackClient,
    player: SpotfurryState,
    active: Boolean
): QueueData {
    if (!active || !player.isSpotifyPlayback || player.isSpotifyNotice) return QueueData()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val account = session.accountChanges.collectAsStateWithLifecycle().value
    if (!player.remoteSnapshotFor(account)) return QueueData(message = "正在同步播放设备…")
    val generation = player.spotifyGeneration
    val track = player.currentTrack.id
    val device = player.remoteTarget?.id
    val shuffle = player.shuffleEnabled
    var result by remember(account, generation, track, device, shuffle) { mutableStateOf(QueueData()) }
    LaunchedEffect(lifecycle, account, generation, track, device, shuffle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val ticket = watchPlayback.remoteEpoch ?: return@repeatOnLifecycle
            fun current() = ticket == watchPlayback.remoteEpoch && account == session.accountGeneration() &&
                player.remoteSelected(account, ticket) && player.remoteSnapshotFor(account) &&
                generation == player.spotifyGeneration && track == player.currentTrack.id &&
                device == player.remoteTarget?.id && shuffle == player.shuffleEnabled
            if (!current()) return@repeatOnLifecycle
            val response = session.authorized(READ_PLAYBACK) { token ->
                if (current()) api.upcoming(token)
                else Result.failure(SpotifySessionException("CHANGED"))
            }
            currentCoroutineContext().ensureActive()
            if (current()) {
                result = response.fold({ QueueData(rows = it) }, { QueueData(message = it.spotifyHint()) })
            }
        }
    }
    return result
}
