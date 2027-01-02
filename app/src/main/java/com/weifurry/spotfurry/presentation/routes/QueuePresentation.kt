package com.weifurry.spotfurry.presentation.routes

import com.weifurry.spotfurry.data.spotify.SpotifyLibrarySong
import com.weifurry.spotfurry.playback.WatchQueueItem
import com.weifurry.spotfurry.playback.WatchQueueView
import com.weifurry.spotfurry.presentation.model.RepeatMode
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
    val demo: Track? = null,
    val localSlot: Int? = null,
    busy: Boolean = false,
    val explicit: Boolean = false
) {
    // The slot identifies the row even when it cannot currently be selected.
    val selectableSlot = localSlot?.takeUnless { current || busy }
}

internal class QueueControls(
    val shuffle: Boolean,
    val repeat: RepeatMode,
    val canShuffle: Boolean,
    val canRepeat: Boolean,
    val canSkip: Boolean
) {
    constructor(state: SpotfurryState) : this(
        shuffle = state.shuffleEnabled,
        repeat = state.repeatMode,
        canShuffle = !Tap.Shuffle.blockedBy(state),
        canRepeat = !Tap.Repeat.blockedBy(state),
        canSkip = !Tap.Next.blockedBy(state)
    )
}

internal val WatchQueueView.queueNotice: String?
    get() = when {
        !message.isNullOrBlank() -> message
        busy -> "正在切换曲目…"
        else -> null
    }

private fun WatchQueueView.asQueuePresentation(): QueuePresentation {
    fun WatchQueueItem.row(current: Boolean) = QueueSong(
        song.name, song.artists, song.coverUrl, current = current, localSlot = slot, busy = busy,
        explicit = song.explicit
    )
    return QueuePresentation(
        source = source.ifBlank { "这只手表" },
        songs = buildList {
            add(current.row(current = true))
            upcoming.forEach { add(it.row(current = false)) }
        },
        message = queueNotice ?: if (upcoming.isEmpty()) "暂无后续歌曲" else null,
        controls = QueueControls(
            shuffle = shuffle, repeat = repeat, canShuffle = !busy, canRepeat = !busy,
            canSkip = canNext && !busy
        )
    )
}

/** A watch session takes precedence over any cached remote snapshot or demo. */
internal fun SpotfurryState.queuePresentation(
    upcoming: List<SpotifyLibrarySong>? = null,
    queueMessage: String? = null,
    localTitle: String? = null,
    localArtist: String? = null,
    localCover: String? = null,
    watchQueue: WatchQueueView? = null
): QueuePresentation {
    if (watchQueue != null) return watchQueue.asQueuePresentation()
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
                    add(QueueSong(it.name, it.artists, it.coverUrl, explicit = it.explicit))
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
