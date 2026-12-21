package com.weifurry.spotfurry.presentation.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.weifurry.spotfurry.presentation.model.Playlist
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.model.formatClock

private val EmptyTrack =
    Track(
        id = "empty",
        title = "暂无播放",
        artist = "等待播放内容",
        durationSeconds = 0
    )

internal class SpotfurryState internal constructor(
    val playlists: List<Playlist>,
    initialQueue: List<Track>,
    initialTrackId: String,
    private val shuffleTrackIds: (List<String>) -> List<String> = { it.shuffled() }
) {
    var queue by mutableStateOf(initialQueue)
        private set

    var currentTrackId by mutableStateOf(initialTrackId)
        private set

    var isPlaying by mutableStateOf(initialQueue.isNotEmpty())
        private set

    private var likedTrackIds by mutableStateOf(emptySet<String>())

    val isLiked: Boolean
        get() = !isSpotifyNotice && queue.isNotEmpty() && currentTrack.id in likedTrackIds

    private var shuffleOrder by mutableStateOf(emptyList<String>())

    private var shufflePosition by mutableIntStateOf(0)

    var shuffleEnabled by mutableStateOf(false)
        private set

    var repeatMode by mutableStateOf(RepeatMode.Queue)
        private set

    var progress by mutableFloatStateOf(if (initialQueue.isEmpty()) 0f else 0.22f)
        private set

    var hasProgress by mutableStateOf(initialQueue.isNotEmpty())
        private set

    var volumePercent by mutableStateOf<Int?>(72)
        private set

    // A remote snapshot (even one named "Watch") is not a local audio session.
    private enum class Origin { Preview, SpotifyRemote, SpotifyNotice, SpotifyDisconnected }

    private var origin by mutableStateOf(Origin.Preview)
    private var remoteDeviceName by mutableStateOf<String?>(null)

    // A scope change invalidates pending reads, including errors from a previous account.
    var spotifyGeneration by mutableIntStateOf(0)
        private set

    private var latestRead = 0L

    fun openSpotifyRemote() {
        spotifyGeneration++
        showSpotifyPlaybackNotice("正在同步 Spotify", "正在读取播放设备")
    }

    fun disconnectSpotify(title: String) {
        spotifyGeneration++
        if (isSpotifyPlayback) {
            showSpotifyPlaybackNotice(title, "请在音乐库中重新扫码")
            origin = Origin.SpotifyDisconnected
        }
    }

    fun beginSpotifyRead(): Long = ++latestRead

    fun acceptsSpotifyResult(generation: Int, read: Long? = null): Boolean =
        shouldPollSpotify && generation == spotifyGeneration && (read == null || read == latestRead)

    val isSpotifyPlayback: Boolean
        get() = origin != Origin.Preview

    val shouldPollSpotify: Boolean
        get() = origin == Origin.SpotifyRemote || origin == Origin.SpotifyNotice

    val isSpotifyNotice: Boolean
        get() = origin == Origin.SpotifyNotice || origin == Origin.SpotifyDisconnected

    val playbackLabel: String
        get() = when (origin) {
            Origin.Preview -> when {
                queue.isEmpty() -> "暂无播放"
                isPlaying -> "演示播放"
                else -> "演示暂停"
            }
            Origin.SpotifyRemote -> if (isPlaying) "遥控 · 播放中" else "遥控 · 已暂停"
            Origin.SpotifyNotice, Origin.SpotifyDisconnected -> "Spotify 提示"
        }

    val currentTrack: Track
        get() = queue.firstOrNull { it.id == currentTrackId } ?: queue.firstOrNull() ?: EmptyTrack

    val playbackSummary: String
        get() {
            if (queue.isEmpty()) {
                return "暂无播放内容"
            }

            if (isSpotifyNotice) return playbackLabel
            val device = remoteDeviceName?.let { " · $it" }.orEmpty()
            return "$playbackLabel$device  $timeRangeLabel"
        }

    val timeRangeLabel: String
        get() {
            if (queue.isEmpty()) {
                return "0:00 / 0:00"
            }

            if (!hasProgress) return "--:-- / ${currentTrack.durationLabel}"

            val elapsed =
                (currentTrack.durationSeconds * progress)
                    .toInt()
                    .coerceIn(0, currentTrack.durationSeconds)
            return "${formatClock(elapsed)} / ${currentTrack.durationLabel}"
        }

    val nextTrackLabel: String
        get() {
            if (isSpotifyPlayback) return "由 Spotify 播放设备决定"
            if (queue.size < 2) {
                return "当前队列中没有其他歌曲"
            }

            val nextIndex =
                nextTrackId()
                    ?.let { id -> queue.indexOfFirst { it.id == id } }
                    ?.takeIf { it != -1 }
                    ?: return "已到队列末尾"

            val nextTrack = queue[nextIndex]
            return "${nextTrack.title}  ${nextTrack.artist}"
        }

    fun selectQueueItem(track: Track) {
        // Remote rows open the detail screen; only a preview selection starts a timer.
        if (origin != Origin.Preview || track !in queue) return
        currentTrackId = track.id
        progress = 0f
        isPlaying = true
        rebuildShuffleOrderIfNeeded()
    }

    fun loadPlaylist(playlist: Playlist) {
        if (isSpotifyPlayback) {
            spotifyGeneration++
            shuffleEnabled = false
            shuffleOrder = emptyList()
            shufflePosition = 0
            repeatMode = RepeatMode.Queue
            volumePercent = 72
        }
        origin = Origin.Preview
        remoteDeviceName = null
        queue = playlist.tracks
        currentTrackId = playlist.tracks.firstOrNull()?.id ?: EmptyTrack.id
        progress = 0f
        isPlaying = playlist.tracks.isNotEmpty()
        hasProgress = playlist.tracks.isNotEmpty()
        rebuildShuffleOrderIfNeeded()
    }

    fun syncSpotifyPlayback(
        track: Track,
        progress: Float?,
        isPlaying: Boolean,
        shuffleEnabled: Boolean,
        repeatMode: RepeatMode,
        volumePercent: Int?,
        deviceName: String?
    ) {
        queue = listOf(track)
        currentTrackId = track.id
        hasProgress = progress != null && progress.isFinite()
        this.progress = progress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        this.isPlaying = isPlaying
        this.shuffleEnabled = shuffleEnabled
        this.repeatMode = repeatMode
        // Do not fall back to the demo volume when the current device reports none.
        this.volumePercent = volumePercent?.takeIf { it in 0..100 }
        origin = Origin.SpotifyRemote
        remoteDeviceName = deviceName?.takeIf { it.isNotBlank() }
        rebuildShuffleOrderIfNeeded()
    }

    fun showSpotifyPlaybackNotice(
        title: String,
        detail: String
    ) {
        val statusTrack =
            Track(
                id = "spotify-status",
                title = title,
                artist = detail,
                durationSeconds = 0
            )
        queue = listOf(statusTrack)
        currentTrackId = statusTrack.id
        progress = 0f
        isPlaying = false
        origin = Origin.SpotifyNotice
        hasProgress = false
        remoteDeviceName = null
        volumePercent = null
        shuffleOrder = emptyList()
        shufflePosition = 0
    }

    fun togglePlayPause() {
        if (origin != Origin.Preview || queue.isEmpty()) {
            return
        }

        if (!isPlaying && progress >= 1f) {
            progress = 0f
        }
        isPlaying = !isPlaying
    }

    fun skipNext() {
        if (origin != Origin.Preview || queue.isEmpty()) {
            return
        }

        ensureShuffleOrder()
        val nextTrackId = nextTrackId()
        if (nextTrackId == null) {
            progress = 1f
            isPlaying = false
            return
        }

        currentTrackId = nextTrackId
        progress = 0f
        isPlaying = true
        syncShufflePosition()
    }

    fun skipPrevious() {
        if (origin != Origin.Preview || queue.isEmpty()) {
            return
        }

        if (progress > 0.12f) {
            progress = 0f
            return
        }

        ensureShuffleOrder()
        val previousTrackId = previousTrackId() ?: currentTrackId

        currentTrackId = previousTrackId
        progress = 0f
        isPlaying = true
        syncShufflePosition()
    }

    fun toggleLike() {
        if (isSpotifyNotice || queue.isEmpty()) {
            return
        }

        likedTrackIds =
            if (isLiked) {
                likedTrackIds - currentTrack.id
            } else {
                likedTrackIds + currentTrack.id
            }
    }

    fun toggleShuffle() {
        if (origin != Origin.Preview) return
        shuffleEnabled = !shuffleEnabled
        if (shuffleEnabled) {
            rebuildShuffleOrder()
        } else {
            shuffleOrder = emptyList()
            shufflePosition = 0
        }
    }

    fun cycleRepeat() {
        if (origin != Origin.Preview) return
        repeatMode =
            when (repeatMode) {
                RepeatMode.Off -> RepeatMode.Queue
                RepeatMode.Queue -> RepeatMode.Track
                RepeatMode.Track -> RepeatMode.Off
            }
    }

    fun changeVolume(delta: Int) {
        if (origin != Origin.Preview) return
        volumePercent = ((volumePercent ?: return) + delta).coerceIn(0, 100)
    }

    fun advancePreviewBySeconds(seconds: Int) {
        // An effect may finish its delay after pause or a switch to remote playback.
        if (origin != Origin.Preview || !isPlaying || seconds <= 0 || queue.isEmpty()) return

        val durationSeconds = currentTrack.durationSeconds.coerceAtLeast(1)
        val nextProgress = progress + seconds.toFloat() / durationSeconds

        if (nextProgress < 1f) {
            progress = nextProgress
            return
        }

        when (repeatMode) {
            RepeatMode.Track -> progress = 0f
            RepeatMode.Queue -> skipNext()
            RepeatMode.Off -> {
                ensureShuffleOrder()
                if (nextTrackId() == null) {
                    progress = 1f
                    isPlaying = false
                } else {
                    skipNext()
                }
            }
        }
    }

    private fun nextTrackId(): String? {
        if (queue.isEmpty()) {
            return null
        }

        if (repeatMode == RepeatMode.Track) {
            return currentTrackId
        }

        if (shuffleEnabled) {
            val order = activeShuffleOrder()
            val nextPosition = currentShufflePosition(order) + 1
            if (nextPosition < order.size) {
                return order[nextPosition]
            }
            return if (repeatMode == RepeatMode.Queue) order.firstOrNull() else null
        }

        val nextIndex = currentIndex() + 1
        if (nextIndex < queue.size) {
            return queue[nextIndex].id
        }
        return if (repeatMode == RepeatMode.Queue) queue.firstOrNull()?.id else null
    }

    private fun previousTrackId(): String? {
        if (queue.isEmpty()) {
            return null
        }

        if (repeatMode == RepeatMode.Track) {
            return currentTrackId
        }

        if (shuffleEnabled) {
            val order = activeShuffleOrder()
            val previousPosition = currentShufflePosition(order) - 1
            if (previousPosition >= 0) {
                return order[previousPosition]
            }
            return if (repeatMode == RepeatMode.Queue) order.lastOrNull() else null
        }

        val previousIndex = currentIndex() - 1
        if (previousIndex >= 0) {
            return queue[previousIndex].id
        }
        return if (repeatMode == RepeatMode.Queue) queue.lastOrNull()?.id else null
    }

    private fun ensureShuffleOrder() {
        if (!shuffleEnabled) {
            return
        }

        val queueIds = queue.map { it.id }
        if (shuffleOrder.toSet() != queueIds.toSet() || currentTrackId !in shuffleOrder) {
            rebuildShuffleOrder()
            return
        }

        syncShufflePosition()
    }

    private fun activeShuffleOrder(): List<String> {
        val queueIds = queue.map { it.id }
        if (shuffleOrder.toSet() == queueIds.toSet() && currentTrackId in shuffleOrder) {
            return shuffleOrder
        }

        return listOf(currentTrack.id) + queueIds.filterNot { it == currentTrack.id }
    }

    private fun currentShufflePosition(order: List<String>): Int =
        order.indexOf(currentTrackId).takeIf { it >= 0 } ?: 0

    private fun rebuildShuffleOrderIfNeeded() {
        if (shuffleEnabled) {
            rebuildShuffleOrder()
        }
    }

    private fun rebuildShuffleOrder() {
        val queueIds = queue.map { it.id }
        if (queueIds.isEmpty()) {
            shuffleOrder = emptyList()
            shufflePosition = 0
            return
        }

        val currentId = currentTrack.id
        val remainingIds = queueIds.filterNot { it == currentId }
        shuffleOrder = listOf(currentId) + shuffleTrackIds(remainingIds)
        shufflePosition = 0
    }

    private fun syncShufflePosition() {
        if (!shuffleEnabled) {
            return
        }

        shufflePosition = shuffleOrder.indexOf(currentTrackId).takeIf { it >= 0 } ?: 0
    }

    private fun currentIndex(): Int {
        val index = queue.indexOfFirst { it.id == currentTrackId }
        return if (index == -1) 0 else index
    }

    companion object {
        fun preview(): SpotfurryState {
            val playlists = previewPlaylists()
            val initialQueue = playlists.first().tracks
            return SpotfurryState(
                playlists = playlists,
                initialQueue = initialQueue,
                initialTrackId = initialQueue.first().id
            )
        }
    }
}
