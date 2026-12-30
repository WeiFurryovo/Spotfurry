package com.weifurry.spotfurry.presentation.player

import com.weifurry.spotfurry.data.spotify.LibraryBinding
import com.weifurry.spotfurry.data.spotify.LibraryOrigin
import com.weifurry.spotfurry.playback.RemoteDevice
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.weifurry.spotfurry.presentation.model.Playlist
import com.weifurry.spotfurry.presentation.model.RepeatMode
import com.weifurry.spotfurry.presentation.model.Track
import com.weifurry.spotfurry.presentation.model.formatClock
import kotlin.math.roundToInt
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val EmptyTrack =
    Track(
        id = "empty",
        title = "暂无播放",
        artist = "等待播放内容",
        durationSeconds = 0
    )

// Only demo identifiers are saved. Never put remote songs, device names or tokens in saved state.
@Serializable
private data class PreviewBookmark(
    val playlist: String,
    val track: String,
    val elapsed: Int,
    val playing: Boolean,
    val volume: Int,
    val repeat: RepeatMode,
    val shuffle: List<String>,
    val liked: List<String>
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
        get() = !isSpotifyPlayback && queue.isNotEmpty() && currentTrack.id in likedTrackIds

    private var shuffleOrder by mutableStateOf(emptyList<String>())

    private var shufflePosition by mutableIntStateOf(0)

    var shuffleEnabled by mutableStateOf(false)
        private set

    var repeatMode by mutableStateOf(RepeatMode.Queue)
        private set

    private var elapsedSeconds by mutableIntStateOf(0)
    private var remoteProgress by mutableFloatStateOf(0f)

    val progress: Float
        get() = if (isSpotifyPlayback) remoteProgress
        else (elapsedSeconds.toFloat() / currentTrack.durationSeconds.coerceAtLeast(1)).coerceIn(0f, 1f)

    var hasProgress by mutableStateOf(initialQueue.isNotEmpty())
        private set

    var volumePercent by mutableStateOf<Int?>(72)
        private set

    // A remote snapshot (even one named "Watch") is not a local audio session.
    private enum class Origin { Preview, SpotifyRemote, SpotifyNotice, SpotifySuspended }

    private var origin by mutableStateOf(Origin.Preview)
    var remoteTarget by mutableStateOf<RemoteDevice?>(null)
        private set
    var remoteBinding by mutableStateOf<LibraryBinding?>(null)
        private set

    /** Long-only calls are Web-only, even when the two account counters happen to match. */
    fun remoteSnapshotFor(account: Long) = remoteSnapshotFor(LibraryBinding(LibraryOrigin.WEB, account))
    fun remoteSnapshotFor(owner: LibraryBinding) = origin == Origin.SpotifyRemote && remoteBinding == owner
    // Cancel in-progress gestures on a Desktop reconnect or device change. Web polling
    // recreates the target object on every read, so use its stable device ID there.
    val remoteControlKey: Any?
        get() = if (remoteBinding?.origin == LibraryOrigin.LOCAL) remoteTarget else remoteTarget?.id

    var controlAllowed by mutableStateOf(true)
        private set
    var disallowed by mutableStateOf(emptySet<String>())
        private set
    var remoteDeviceName by mutableStateOf<String?>(null)
        private set

    // A scope change invalidates pending reads, including errors from a previous account.
    var spotifyGeneration by mutableIntStateOf(0)
        private set

    private var latestRead = 0L

    // An OAuth login is not a request to monitor another device. Bind even the first
    // pending read and notices to the choice made before any network work began.
    private var remoteEpoch: Long? = null

    fun openSpotifyRemote(account: Long, epoch: Long) = openSpotifyRemote(LibraryBinding(LibraryOrigin.WEB, account), epoch)

    fun openSpotifyRemote(owner: LibraryBinding, epoch: Long) {
        spotifyGeneration++
        remoteBinding = owner
        remoteEpoch = epoch
        showSpotifyPlaybackNotice("正在同步遥控", "正在读取播放设备")
    }

    fun remoteSelected(account: Long, epoch: Long?) = remoteSelected(LibraryBinding(LibraryOrigin.WEB, account), epoch)

    fun remoteSelected(owner: LibraryBinding, epoch: Long?): Boolean =
        isSpotifyPlayback && epoch != null && remoteEpoch == epoch && remoteBinding == owner

    fun reconcileRemote(account: Long, epoch: Long?, local: Long? = null) {
        val owner = remoteBinding
        if (!isSpotifyPlayback) return
        if (owner == null || !remoteSelected(owner, epoch) ||
            owner.generation != (if (owner.origin == LibraryOrigin.LOCAL) local else account)) returnToIdle()
    }

    fun disconnectSpotify(title: String) {
        suspendSpotify(title, "请在音乐库中重新扫码")
    }

    // A suspended view is not a playable item. Explicitly reopen the remote to retry.
    fun suspendSpotify(title: String, detail: String) {
        spotifyGeneration++
        if (isSpotifyPlayback) {
            showSpotifyPlaybackNotice(title, detail)
            origin = Origin.SpotifySuspended
        }
    }

    fun beginSpotifyRead(): Long = ++latestRead

    fun invalidateSpotifyReads() { latestRead++ }

    fun acceptsSpotifyResult(generation: Int, read: Long? = null): Boolean =
        shouldPollSpotify && generation == spotifyGeneration && (read == null || read == latestRead)

    val isSpotifyPlayback: Boolean
        get() = origin != Origin.Preview

    val shouldPollSpotify: Boolean
        get() = origin == Origin.SpotifyRemote || origin == Origin.SpotifyNotice

    val isSpotifyNotice: Boolean
        get() = origin == Origin.SpotifyNotice || origin == Origin.SpotifySuspended

    val playbackLabel: String
        get() = when (origin) {
            Origin.Preview -> when {
                queue.isEmpty() -> "暂无播放"
                isPlaying -> "演示播放"
                else -> "演示暂停"
            }
            Origin.SpotifyRemote -> (if (controlAllowed) "遥控" else "只读") + if (isPlaying) " · 播放中" else " · 已暂停"
            Origin.SpotifyNotice, Origin.SpotifySuspended -> "Spotify 提示"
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

            return "${formatClock(elapsedSeconds)} / ${currentTrack.durationLabel}"
        }

    val nextTrackLabel: String
        get() {
            if (isSpotifyPlayback) return "由 Spotify 播放设备决定"
            if (queue.size < 2) {
                return "当前队列中没有其他歌曲"
            }

            val nextIndex =
                nextTrackId(manual = true)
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
        elapsedSeconds = 0
        isPlaying = true
        rebuildShuffleOrderIfNeeded()
    }

    /** Leaving a view is not a play, pause, transfer, or logout request. */
    fun returnToIdle() {
        spotifyGeneration++
        origin = Origin.Preview
        remoteBinding = null
        remoteEpoch = null
        remoteTarget = null
        remoteDeviceName = null
        controlAllowed = false
        disallowed = emptySet()
        remoteProgress = 0f
        queue = emptyList()
        currentTrackId = EmptyTrack.id
        isPlaying = false
        hasProgress = false
        elapsedSeconds = 0
        shuffleEnabled = false
        shuffleOrder = emptyList()
        shufflePosition = 0
        volumePercent = null
        repeatMode = RepeatMode.Queue
    }

    fun loadPlaylist(playlist: Playlist) {
        if (isSpotifyPlayback || queue.isEmpty()) {
            spotifyGeneration++
            shuffleEnabled = false
            shuffleOrder = emptyList()
            shufflePosition = 0
            repeatMode = RepeatMode.Queue
            volumePercent = 72
        }
        origin = Origin.Preview
        remoteBinding = null
        remoteEpoch = null
        controlAllowed = true
        disallowed = emptySet()
        remoteDeviceName = null
        remoteTarget = null
        queue = playlist.tracks
        currentTrackId = playlist.tracks.firstOrNull()?.id ?: EmptyTrack.id
        elapsedSeconds = 0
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
        deviceName: String?,
        positionMs: Long? = null,
        disallowed: Set<String> = emptySet(),
        controlAllowed: Boolean = true,
        target: RemoteDevice? = null,
        account: Long? = null,
        owner: LibraryBinding? = account?.let { LibraryBinding(LibraryOrigin.WEB, it) }
    ) {
        remoteBinding = owner
        queue = listOf(track)
        currentTrackId = track.id
        hasProgress = progress != null && progress.isFinite()
        remoteProgress = progress?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        val duration = track.durationSeconds.coerceAtLeast(0)
        elapsedSeconds = if (positionMs == null) {
            (remoteProgress * duration).roundToInt().coerceIn(0, duration)
        } else {
            (positionMs / 1000L).coerceIn(0L, duration.toLong()).toInt()
        }
        this.isPlaying = isPlaying
        this.shuffleEnabled = shuffleEnabled
        this.repeatMode = repeatMode
        // Do not fall back to the demo volume when the current device reports none.
        this.volumePercent = volumePercent?.takeIf { it in 0..100 }
        this.disallowed = disallowed
        this.controlAllowed = controlAllowed
        remoteTarget = target.takeIf { controlAllowed }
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
        elapsedSeconds = 0
        remoteProgress = 0f
        isPlaying = false
        origin = Origin.SpotifyNotice
        shuffleEnabled = false
        repeatMode = RepeatMode.Off
        controlAllowed = false
        hasProgress = false
        disallowed = emptySet()
        remoteDeviceName = null
        remoteTarget = null
        volumePercent = null
        shuffleOrder = emptyList()
        shufflePosition = 0
    }

    fun togglePlayPause() {
        if (origin != Origin.Preview || queue.isEmpty()) {
            return
        }

        if (!isPlaying && progress >= 1f) {
            elapsedSeconds = 0
        }
        isPlaying = !isPlaying
    }

    fun skipNext() {
        if (origin != Origin.Preview || queue.isEmpty()) {
            return
        }

        ensureShuffleOrder()
        val nextTrackId = nextTrackId(manual = true)
        if (nextTrackId == null) {
            elapsedSeconds = currentTrack.durationSeconds.coerceAtLeast(0)
            isPlaying = false
            return
        }

        currentTrackId = nextTrackId
        elapsedSeconds = 0
        isPlaying = true
        syncShufflePosition()
    }

    fun skipPrevious() {
        if (origin != Origin.Preview || queue.isEmpty()) {
            return
        }

        if (progress > 0.12f) {
            elapsedSeconds = 0
            return
        }

        ensureShuffleOrder()
        val previousTrackId = previousTrackId() ?: currentTrackId

        currentTrackId = previousTrackId
        elapsedSeconds = 0
        isPlaying = true
        syncShufflePosition()
    }

    fun toggleLike() {
        if (isSpotifyPlayback || queue.isEmpty()) {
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
        repeatMode = repeatMode.nextMode()
    }

    fun changeVolume(delta: Int) {
        if (origin != Origin.Preview) return
        volumePercent = ((volumePercent ?: return) + delta).coerceIn(0, 100)
    }

    fun advancePreviewBySeconds(seconds: Int) {
        // An effect may finish its delay after pause or a switch to remote playback.
        if (origin != Origin.Preview || !isPlaying || seconds <= 0 || queue.isEmpty()) return

        val durationSeconds = currentTrack.durationSeconds.coerceAtLeast(1)
        // Accumulating a fractional Float once per second can miss the exact end of a track.
        val nextSeconds = elapsedSeconds.toLong() + seconds
        if (nextSeconds < durationSeconds) {
            elapsedSeconds = nextSeconds.toInt()
            return
        }

        when (repeatMode) {
            RepeatMode.Track -> elapsedSeconds = 0
            RepeatMode.Queue -> skipNext()
            RepeatMode.Off -> {
                ensureShuffleOrder()
                if (nextTrackId() == null) {
                    elapsedSeconds = currentTrack.durationSeconds.coerceAtLeast(0)
                    isPlaying = false
                } else {
                    skipNext()
                }
            }
        }
    }

    private fun nextTrackId(manual: Boolean = false): String? {
        if (queue.isEmpty()) {
            return null
        }

        if (!manual && repeatMode == RepeatMode.Track) return currentTrackId
        val wrap = repeatMode == RepeatMode.Queue || (manual && repeatMode == RepeatMode.Track)
        if (shuffleEnabled) {
            val order = activeShuffleOrder()
            val nextPosition = currentShufflePosition(order) + 1
            if (nextPosition < order.size) {
                return order[nextPosition]
            }
            return if (wrap) order.firstOrNull() else null
        }

        val nextIndex = currentIndex() + 1
        if (nextIndex < queue.size) {
            return queue[nextIndex].id
        }
        return if (wrap) queue.firstOrNull()?.id else null
    }

    private fun previousTrackId(): String? {
        if (queue.isEmpty()) {
            return null
        }

        if (shuffleEnabled) {
            val order = activeShuffleOrder()
            val previousPosition = currentShufflePosition(order) - 1
            if (previousPosition >= 0) {
                return order[previousPosition]
            }
            return if (repeatMode != RepeatMode.Off) order.lastOrNull() else null
        }

        val previousIndex = currentIndex() - 1
        if (previousIndex >= 0) {
            return queue[previousIndex].id
        }
        return if (repeatMode != RepeatMode.Off) queue.lastOrNull()?.id else null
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

    fun saveSelection(): String {
        // The Web account and watch epoch cannot be proven after recreation.
        if (isSpotifyPlayback || queue.isEmpty()) return "empty"
        val playlist = playlists.firstOrNull { it.tracks == queue } ?: return "preview"
        val demoIds = playlists.flatMap { it.tracks }.map { it.id }.toSet()
        return Json.encodeToString(
            PreviewBookmark(
                playlist.id, currentTrackId, elapsedSeconds, isPlaying, volumePercent ?: 72,
                repeatMode, if (shuffleEnabled) shuffleOrder else emptyList(),
                likedTrackIds.filter { it in demoIds }
            )
        )
    }

    companion object {
        fun restoreSelection(saved: String): SpotfurryState {
            // Older builds also wrote "remote" for sessions opened implicitly at login.
            if (saved == "empty" || saved == "remote" || saved == "suspended") return initial()
            val bookmark = runCatching { Json.decodeFromString<PreviewBookmark>(saved) }.getOrNull()
                ?: return initial()
            val state = initial()
            val playlist = state.playlists.firstOrNull { it.id == bookmark.playlist } ?: return state
            val selected = playlist.tracks.firstOrNull { it.id == bookmark.track } ?: return state
            state.loadPlaylist(playlist)
            state.currentTrackId = selected.id
            state.elapsedSeconds = bookmark.elapsed.coerceIn(0, selected.durationSeconds)
            state.isPlaying = bookmark.playing
            state.volumePercent = bookmark.volume.coerceIn(0, 100)
            state.repeatMode = bookmark.repeat
            val ids = playlist.tracks.map { it.id }
            if (bookmark.shuffle.size == ids.size && bookmark.shuffle.toSet() == ids.toSet()) {
                state.shuffleEnabled = true
                state.shuffleOrder = bookmark.shuffle
                state.syncShufflePosition()
            }
            state.likedTrackIds = bookmark.liked.toSet().intersect(state.playlists.flatMap { it.tracks }.map { it.id }.toSet())
            return state
        }

        fun initial(): SpotfurryState =
            SpotfurryState(previewPlaylists(), emptyList(), EmptyTrack.id).apply {
                volumePercent = null
                controlAllowed = false
            }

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
