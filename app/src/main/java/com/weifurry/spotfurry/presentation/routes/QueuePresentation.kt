package com.weifurry.spotfurry.presentation.routes

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.player.RemoteCommandQueue.Tap
import com.weifurry.spotfurry.presentation.player.SpotfurryState
import com.weifurry.spotfurry.presentation.player.blockedBy

internal class QueuePresentation(
    val source: String? = null,
    val songs: List<QueueSong> = emptyList(),
    val message: String? = null,
    val controls: QueueControls? = null
)

internal class QueueSong(
    val title: String,
    val artist: String?,
    val coverUrl: String?,
    val current: Boolean = false,
    val demo: Track? = null
)

internal class QueueControls(state: SpotfurryState) {
    val shuffle = state.shuffleEnabled
    val repeat = state.repeatMode
    val canShuffle = !Tap.Shuffle.blockedBy(state)
    val canRepeat = !Tap.Repeat.blockedBy(state)
    val canSkip = !Tap.Next.blockedBy(state)
}

/** A watch session takes precedence over any cached remote snapshot or demo. */
internal fun SpotfurryState.queuePresentation(
    upcoming: List<SpotifyLibrarySong>? = null,
    queueMessage: String? = null,
    localTitle: String? = null,
    localArtist: String? = null,
    localCover: String? = null
): QueuePresentation {
    if (localTitle != null) return QueuePresentation(
        source = "这只手表",
        songs = listOf(QueueSong(localTitle, localArtist, localCover, current = true))
    )
    // Notices occupy a synthetic track in SpotfurryState, not a playable queue slot.
    if (isSpotifyNotice) return QueuePresentation(message = currentTrack.title)
    if (queue.isEmpty()) return QueuePresentation(message = "暂无播放")

    val current = currentTrack
    val controls = QueueControls(this)
    if (isSpotifyPlayback) {
        val message = when {
            !queueMessage.isNullOrBlank() -> queueMessage
            upcoming == null -> "正在加载队列…"
            upcoming.isEmpty() -> "暂无后续歌曲"
            else -> null
        }
        return QueuePresentation(
            source = if (controlAllowed) "Spotify Connect" else "Spotify · 只读",
            songs = buildList {
                add(QueueSong(current.title, current.artist, current.coverUrl, current = true))
                // Queue positions are distinct even when the same song repeats.
                if (message == null) upcoming.orEmpty().forEach {
                    add(QueueSong(it.name, it.artists, it.coverUrl))
                }
            },
            message = message,
            controls = controls
        )
    }

    val playlist = playlists.firstOrNull { it.tracks == queue }
    val currentIndex = queue.indexOf(current)
    return QueuePresentation(
        source = playlist?.let { "演示 · ${it.name}" } ?: "演示",
        songs = queue.mapIndexed { index, track ->
            QueueSong(track.title, track.artist, track.coverUrl, current = index == currentIndex, demo = track)
        },
        controls = controls
    )
}
